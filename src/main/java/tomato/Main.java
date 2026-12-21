package tomato;

import com.sun.net.httpserver.*;
import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.*;
import static tomato.Json.*;
import static tomato.Store.*;
import static tomato.ApiError.*;

/** One JVM deployable. Independent scheduled dispatch worker + virtual-thread HTTP/SSE. */
public final class Main {
    final Config cfg; final Store store; final HttpServer server;
    final ScheduledExecutorService worker=Executors.newSingleThreadScheduledExecutor();
    final ExecutorService executor=Executors.newVirtualThreadPerTaskExecutor();
    final Map<String,Bucket> buckets=new ConcurrentHashMap<>();
    record Bucket(double tokens,long time){}
    volatile long workerHeartbeat=now();
    Main(Config c)throws IOException {
        cfg=c;store=new Store(c);server=HttpServer.create(new InetSocketAddress("0.0.0.0",c.port()),256);
        server.setExecutor(executor);server.createContext("/",this::handle);
        worker.scheduleWithFixedDelay(()->{try{store.dispatch();workerHeartbeat=now();}catch(Exception e){System.err.println("Dispatch worker: "+e.getMessage());}},0,100,TimeUnit.MILLISECONDS);
    }
    void start(){server.start();System.out.println("Tomato Java API listening on "+cfg.port());}
    void stop(){
        server.stop(1);worker.shutdownNow();executor.shutdownNow();
        try{worker.awaitTermination(5,TimeUnit.SECONDS);store.close();}catch(Exception e){System.err.println(e.getMessage());}
    }
    public static void main(String[] args)throws IOException {
        Main app=new Main(Config.env());Runtime.getRuntime().addShutdownHook(new Thread(app::stop));app.start();
    }
    void rate(String key,double capacity,double refill){
        if(!cfg.rateLimit())return;
        if(buckets.size()>100000)buckets.entrySet().removeIf(e->now()-e.getValue().time()>600000);
        final boolean[] reject={false};long t=now();
        buckets.compute(key,(k,old)->{
            double value=old==null?capacity:Math.min(capacity,old.tokens()+(t-old.time())/1000.0*refill);
            if(value<1)reject[0]=true;return new Bucket(reject[0]?value:value-1,t);
        });
        if(reject[0])throw new ApiError(429,"RATE_LIMITED","Too many requests. Retry shortly.");
    }
    Map<String,Object> auth(HttpExchange x){
        String h=x.getRequestHeaders().getFirst("Authorization");if(h==null||!h.regionMatches(true,0,"Bearer ",0,7))throw new ApiError(401,"UNAUTHENTICATED","Bearer token required.");
        Map<String,Object>a=store.authenticate(h.substring(7));rate("actor:"+a.get("id"),120,30);return a;
    }
    static byte[] read(HttpExchange x,int max)throws IOException {
        try(InputStream in=x.getRequestBody()){byte[] raw=in.readNBytes(max+1);if(raw.length>max)throw new ApiError(413,"PAYLOAD_TOO_LARGE","Request body too large.");return raw;}
    }
    static Map<String,Object> body(HttpExchange x)throws IOException{return map(parse(new String(read(x,524288),StandardCharsets.UTF_8)));}
    static void response(HttpExchange x,int status,Object payload)throws IOException{
        byte[] raw=stringify(payload).getBytes(StandardCharsets.UTF_8);x.getResponseHeaders().set("Content-Type","application/json; charset=utf-8");x.sendResponseHeaders(status,raw.length);
        try(OutputStream out=x.getResponseBody()){out.write(raw);}
    }
    static void sendError(HttpExchange x,ApiError e)throws IOException{
        if(e.status==401)x.getResponseHeaders().set("WWW-Authenticate","Bearer");
        if(e.status==429)x.getResponseHeaders().set("Retry-After","1");
        response(x,e.status,obj("error",obj("code",e.code,"message",e.getMessage())));
    }
    void handle(HttpExchange x)throws IOException {
        try {
            x.getResponseHeaders().set("X-Content-Type-Options","nosniff");x.getResponseHeaders().set("Referrer-Policy","no-referrer");
            String path=x.getRequestURI().getPath(),m=x.getRequestMethod();String[] p=path.split("/");
            if(m.equals("GET")&&Set.of("/","/index.html","/app.js","/style.css","/docs","/openapi.json").contains(path)){staticFile(x,path);return;}
            if(path.equals("/healthz")&&m.equals("GET")){
                var h=store.health();if(now()-workerHeartbeat>30000){h.put("status","degraded");h.put("worker","unavailable");}
                response(x,"ok".equals(h.get("status"))?200:503,h);return;
            }
            if(path.equals("/api/eval/actors")&&m.equals("POST")){response(x,200,store.evalActors(body(x)));return;}
            if(path.equals("/api/payments/webhook")&&m.equals("POST")){response(x,200,store.payment(read(x,65536),x.getRequestHeaders().getFirst("X-Signature")));return;}
            if(path.equals("/api/auth/register")&&m.equals("POST")){
                rate("register:"+x.getRemoteAddress().getAddress(),15,.25);Map<String,Object>b=body(x);response(x,201,store.register("customer",s(b,"email"),s(b,"password"),0,b.get("location")==null?null:point(b.get("location"))));return;
            }
            if(path.equals("/api/auth/login")&&m.equals("POST")){
                rate("login:"+x.getRemoteAddress().getAddress(),15,.25);Map<String,Object>b=body(x);response(x,200,store.login(s(b,"email"),s(b,"password")));return;
            }
            if(!path.startsWith("/api/"))throw missing("Endpoint");
            Map<String,Object>a=auth(x);
            if(path.equals("/api/admin/actors")&&m.equals("POST")){
                role(a,"admin");Map<String,Object>b=body(x);String role=s(b,"role");int cap=b.get("capacity")==null?2:Math.toIntExact(n(b,"capacity"));
                response(x,201,store.register(role,s(b,"email"),s(b,"password"),cap,b.get("location")==null?null:point(b.get("location"))));return;
            }
            if(path.equals("/api/admin/delays")&&m.equals("GET")){response(x,200,store.ops(a));return;}
            if(path.equals("/api/support/ask")&&m.equals("POST")){
                Map<String,Object> request=body(x);String question=str(pick(request,"question","message","query"));
                if(question.isBlank()||question.length()>1000)throw bad("Invalid question");
                // Authorize before optional external model call, then use fresh
                // authorized context for the rendered answer after it returns.
                store.support(a,request,new SupportAI.Intent("location","local_intent"));
                response(x,200,store.support(a,request,SupportAI.resolve(question)));return;
            }
            if(path.equals("/api/orders")&&m.equals("POST")){
                Store.Created created=store.createOrder(a,body(x),x.getRequestHeaders().getFirst("Idempotency-Key"));
                if(!created.fresh())x.getResponseHeaders().set("Idempotent-Replayed","true");response(x,created.fresh()?201:200,created.order());return;
            }
            if(p.length>=4&&p[1].equals("api")&&p[2].equals("orders")){
                String oid=p[3];
                if(p.length==4&&m.equals("GET")){response(x,200,store.readOrder(a,oid));return;}
                if(p.length==5&&p[4].equals("status")&&m.equals("POST")){response(x,200,store.status(a,oid,s(body(x),"status")));return;}
                if(p.length==5&&p[4].equals("tracking")&&m.equals("GET")){response(x,200,store.tracking(a,oid));return;}
                if(p.length==5&&p[4].equals("track")&&m.equals("GET")){store.tracking(a,oid);sse(x,a,oid);return;}
            }
            if(p.length>=4&&p[1].equals("api")&&p[2].equals("riders")){
                String rid=p[3];
                if(p.length==4&&m.equals("GET")){response(x,200,store.rider(a,rid));return;}
                if(p.length==5&&p[4].equals("location")&&m.equals("POST")){response(x,200,store.location(a,rid,body(x)));return;}
                if(p.length==5&&p[4].equals("offers")&&m.equals("GET")){response(x,200,store.listOffers(a,rid));return;}
                if(p.length==5&&p[4].equals("route")&&m.equals("GET")){response(x,200,store.riderRoute(a,rid));return;}
                if(p.length==7&&p[4].equals("offers")&&p[6].equals("accept")&&m.equals("POST")){response(x,200,store.accept(a,rid,p[5]));return;}
            }
            throw missing("Endpoint");
        }catch(ApiError e){sendError(x,e);}
        catch(IllegalArgumentException|ArithmeticException e){sendError(x,bad("Invalid request: "+e.getMessage()));}
        catch(IOException e){/* Client disconnected or socket closed. */}
        catch(Exception e){System.err.println("Request failed: "+e.getClass().getSimpleName());sendError(x,new ApiError(500,"INTERNAL_ERROR","Unexpected server error."));}
        finally{x.close();}
    }
    void sse(HttpExchange x,Map<String,Object>a,String id)throws IOException{
        x.getResponseHeaders().set("Content-Type","text/event-stream; charset=utf-8");x.getResponseHeaders().set("Cache-Control","no-cache, no-transform");x.getResponseHeaders().set("X-Accel-Buffering","no");
        x.sendResponseHeaders(200,0);
        try(OutputStream out=x.getResponseBody()){
            String previous="";long last=0,sequence=0;
            while(!Thread.currentThread().isInterrupted()){
                Map<String,Object> snapshot=store.tracking(a,id);String payload=stringify(snapshot);
                if(!payload.equals(previous)){
                    String event="id: "+(++sequence)+"\nevent: tracking\ndata: "+payload+"\n\n";out.write(event.getBytes(StandardCharsets.UTF_8));out.flush();previous=payload;last=now();
                    if(Set.of("DELIVERED","CANCELLED").contains(snapshot.get("status")))return;
                }else if(now()-last>=15000){out.write(": heartbeat\n\n".getBytes(StandardCharsets.UTF_8));out.flush();last=now();}
                // No state lock or journal transaction is held while waiting or streaming.
                Thread.sleep(500);
            }
        }catch(InterruptedException e){Thread.currentThread().interrupt();}catch(IOException ignored){}
    }
    static void staticFile(HttpExchange x,String path)throws IOException{
        String file=switch(path){case "/"->"index.html";case "/docs"->"docs.html";default->path.substring(1);};
        String content=file.endsWith(".html")?"text/html; charset=utf-8":file.endsWith(".js")?"text/javascript; charset=utf-8":file.endsWith(".css")?"text/css; charset=utf-8":"application/json; charset=utf-8";
        try(InputStream in=Main.class.getResourceAsStream("/static/"+file)){
            if(in==null)throw missing("Asset");byte[] data=in.readAllBytes();x.getResponseHeaders().set("Content-Type",content);x.sendResponseHeaders(200,data.length);try(OutputStream out=x.getResponseBody()){out.write(data);}
        }
    }
}
