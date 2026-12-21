package tomato;

import java.io.IOException;
import java.math.BigDecimal;
import java.security.MessageDigest;
import java.util.*;
import static tomato.Json.*;
import static tomato.ApiError.*;
import static java.nio.charset.StandardCharsets.UTF_8;

/** Single-writer transactional domain store. All mutating methods share this
 * monitor; complete transitions are persisted as one forced journal frame. */
final class Store implements AutoCloseable {
    final Config config;
    final Journal journal;
    final Map<String,Map<String,Object>> actors=new HashMap<>(),orders=new HashMap<>(),offers=new HashMap<>(),keys=new HashMap<>(),payments=new HashMap<>();
    final Map<String,String> emails=new HashMap<>(),pendingOrder=new HashMap<>();
    final Map<String,Set<String>> activeByRider=new HashMap<>(),pendingByRider=new HashMap<>(),attemptsByOrder=new HashMap<>(),customerOrders=new HashMap<>();
    final Map<String,Long> jobs=new HashMap<>();
    record Job(String order,long due){}
    final PriorityQueue<Job> due=new PriorityQueue<>(Comparator.comparingLong(Job::due).thenComparing(Job::order));
    final Geo geo=new Geo();
    long revision=0;
    boolean journalFailed=false;
    Store(Config c)throws IOException{
        config=c;journal=new Journal(c.data(),this::apply);
        // Location cache intentionally starts offline after restart; pings resume in <=5s.
        String admin=System.getenv("ADMIN_EMAIL"),pw=System.getenv("ADMIN_PASSWORD");
        if(admin!=null&&pw!=null&&!emails.containsKey(admin.toLowerCase(Locale.ROOT))) register("admin",admin,pw,0,null);
    }
    static String id(){return UUID.randomUUID().toString();}
    static long now(){return System.currentTimeMillis();}
    static String s(Map<String,Object> m,String k){return str(m.get(k));}
    static long n(Map<String,Object> m,String k){return lng(m.get(k));}
    static double d(Map<String,Object> m,String k){return dbl(m.get(k));}
    static boolean yes(Map<String,Object> m,String k){return Boolean.TRUE.equals(m.get(k));}
    static String opt(Map<String,Object> m,String k){Object v=m.get(k);return v==null?null:str(v);}
    static Map<String,Object> copy(Map<String,Object> m,Object... fields){Map<String,Object> out=new LinkedHashMap<>(m);out.putAll(obj(fields));return out;}
    static Map<String,Object> ev(String type,String key,Object value){return obj("type",type,"key",key,"value",value);}
    static boolean liveOrder(Map<String,Object> o){return o!=null&&o.get("rider_id")!=null&&Set.of("READY","PICKED_UP").contains(o.get("status"));}
    static void add(Map<String,Set<String>> map,String key,String val){map.computeIfAbsent(key,k->new HashSet<>()).add(val);}
    static void remove(Map<String,Set<String>> map,String key,String val){Set<String> set=map.get(key);if(set!=null){set.remove(val);if(set.isEmpty())map.remove(key);}}
    static Set<String> getSet(Map<String,Set<String>> m,String k){return m.getOrDefault(k,Set.of());}
    private void apply(List<?> events){
        revision++;
        for(Object item:events){
            Map<String,Object> e=map(item);String type=s(e,"type"),key=s(e,"key");Object value=e.get("value");
            switch(type){
                case "actor" -> {Map<String,Object> a=map(value);actors.put(key,a);if(a.get("email")!=null)emails.put(s(a,"email"),key);}
                case "order" -> {
                    Map<String,Object> next=map(value),old=orders.put(key,next);
                    if(liveOrder(old))remove(activeByRider,s(old,"rider_id"),key);
                    if(liveOrder(next))add(activeByRider,s(next,"rider_id"),key);
                    add(customerOrders,s(next,"customer_id"),key);
                }
                case "offer" -> {
                    Map<String,Object> next=map(value),old=offers.put(key,next);
                    if(old!=null&&"PENDING".equals(old.get("state"))){pendingOrder.remove(s(old,"order_id"),key);remove(pendingByRider,s(old,"rider_id"),key);}
                    if("PENDING".equals(next.get("state"))){pendingOrder.put(s(next,"order_id"),key);add(pendingByRider,s(next,"rider_id"),key);}
                    add(attemptsByOrder,s(next,"order_id"),key);
                }
                case "job" -> {if(value==null)jobs.remove(key);else{long t=lng(value);jobs.put(key,t);due.add(new Job(key,t));}}
                case "key" -> keys.put(key,map(value));
                case "payment" -> payments.put(key,map(value));
                default -> throw new IllegalStateException("Unknown journal record "+type);
            }
        }
    }
    private void commit(List<?> events){
        if(journalFailed)throw new ApiError(503,"STORE_UNAVAILABLE","Persistent store unavailable.");
        try{journal.append(events);}catch(IOException e){journalFailed=true;throw new ApiError(503,"STORE_UNAVAILABLE","Unable to persist transaction.");}
        apply(events);notifyAll();
    }
    static void validateRole(String role){if(!Set.of("customer","restaurant","rider","admin").contains(role))throw bad("Invalid role");}
    static void validatePoint(double lat,double lng){if(!Double.isFinite(lat)||!Double.isFinite(lng)||lat< -90||lat>90||lng< -180||lng>180)throw bad("Invalid location");}
    static Map<String,Object> point(Object input){Map<String,Object> m=map(input);double lat=d(m,m.containsKey("lat")?"lat":"latitude");double lng=d(m,m.containsKey("lng")?"lng":m.containsKey("lon")?"lon":"longitude");validatePoint(lat,lng);return obj("lat",lat,"lng",lng);}
    private Map<String,Object> actorRecord(String role,String email,String password,int capacity,Map<String,Object> p){
        validateRole(role);return obj("id",id(),"role",role,"email",email,"password_hash",password,"capacity",role.equals("rider")?capacity:0,"point",p,"created_at",now());
    }
    private Map<String,Object> authResult(Map<String,Object> a,boolean eval){
        Map<String,Object> out=obj("id",a.get("id"),"token",Crypto.token(s(a,"id"),s(a,"role"),config.jwtSecret()));
        if(!eval)out.put("role",a.get("role"));
        if("rider".equals(a.get("role")))out.put("capacity",a.get("capacity"));
        return out;
    }
    synchronized Map<String,Object> evalActors(Map<String,Object> body){
        if(!config.eval())throw missing("Evaluation endpoint");
        int riders=count(body,"riders"),restaurants=count(body,"restaurants"),customers=count(body,"customers");
        int cap=body.containsKey("rider_capacity")?Math.toIntExact(n(body,"rider_capacity")):2;if(cap<1||cap>20)throw bad("capacity must be 1–20");
        Map<String,Object> p=point(body.get("near"));List<Object> tx=new ArrayList<>(),r=new ArrayList<>(),re=new ArrayList<>(),cu=new ArrayList<>();
        for(String role:List.of("rider","restaurant","customer")){
            int count=switch(role){case "rider"->riders;case "restaurant"->restaurants;default->customers;};
            List<Object> out=switch(role){case "rider"->r;case "restaurant"->re;default->cu;};
            for(int i=0;i<count;i++){Map<String,Object> a=actorRecord(role,null,null,cap,p);tx.add(ev("actor",s(a,"id"),a));out.add(authResult(a,true));}
        }
        commit(tx);
        for(Object row:r)geo.upsert(s(map(row),"id"),d(p,"lat"),d(p,"lng"),now());
        return obj("riders",r,"restaurants",re,"customers",cu);
    }
    static int count(Map<String,Object> m,String k){int n=Math.toIntExact(n(m,k));if(n<0||n>1000)throw bad(k+" must be 0–1000");return n;}
    synchronized Map<String,Object> register(String role,String rawEmail,String pw,int cap,Map<String,Object> point){
        String email=rawEmail.trim().toLowerCase(Locale.ROOT);if(email.length()>254||!email.matches("[^\\s@]+@[^\\s@]+\\.[^\\s@]+"))throw bad("Invalid email");
        if(pw.length()<8||pw.length()>128)throw bad("Password must contain 8–128 characters");
        if(cap<0||cap>20||role.equals("rider")&&cap<1)throw bad("Invalid capacity");
        if(emails.containsKey(email))throw conflict("EMAIL_EXISTS","Email already registered.");
        Map<String,Object>a=actorRecord(role,email,Crypto.password(pw),cap,point);commit(List.of(ev("actor",s(a,"id"),a)));return authResult(a,false);
    }
    synchronized Map<String,Object> login(String email,String pw){
        Map<String,Object> a=actors.get(emails.get(email.trim().toLowerCase(Locale.ROOT)));
        if(a==null||!Crypto.matches(pw,opt(a,"password_hash")))throw new ApiError(401,"BAD_CREDENTIALS","Invalid email or password.");
        return authResult(a,false);
    }
    synchronized Map<String,Object> authenticate(String token){
        Map<String,Object> claims=Crypto.verify(token,config.jwtSecret()),a=actors.get(s(claims,"sub"));
        if(a==null||!a.get("role").equals(claims.get("role")))throw new ApiError(401,"INVALID_TOKEN","Unknown actor.");
        return a;
    }
    static void role(Map<String,Object>a,String... allowed){if(!Arrays.asList(allowed).contains(a.get("role")))throw deny();}
    static void riderAccess(Map<String,Object>a,String rid){if(!"admin".equals(a.get("role"))&&(!"rider".equals(a.get("role"))||!rid.equals(a.get("id"))))throw deny();}
    Map<String,Object> actor(String id,String role){Map<String,Object>a=actors.get(id);if(a==null||!role.equals(a.get("role")))throw missing(role);return a;}
    Map<String,Object> order(String id){Map<String,Object> o=orders.get(id);if(o==null)throw missing("Order");return o;}
    Map<String,Object> visible(Map<String,Object>a,String id){
        Map<String,Object> o=order(id);String r=s(a,"role"),aid=s(a,"id");
        if(!r.equals("admin")&&!aid.equals(o.get(r+"_id")))throw deny();return o;
    }
    static long cents(Object amount){try{BigDecimal b=decimal(amount);if(b.signum()<0||b.precision()>14||b.scale()>2)throw bad("Invalid amount");return b.movePointRight(2).longValueExact();}catch(ArithmeticException|NumberFormatException e){throw bad("Invalid amount");}}
    static Object pick(Map<String,Object> m,String... fields){for(String k:fields)if(m.containsKey(k)&&m.get(k)!=null)return m.get(k);return null;}
    static Map<String,Object> orderPoint(Map<String,Object>b,Map<String,Object>a,String type){
        Object p=type.equals("pickup")?pick(b,"pickup","pickup_location","restaurant_location"):pick(b,"delivery","delivery_location","dropoff","dropoff_location","customer_location");
        if(p!=null)return point(p);
        for(String pre:type.equals("pickup")?List.of("pickup","restaurant"):List.of("delivery","dropoff","customer")){
            Object lat=pick(b,pre+"_lat",pre+"_latitude"),lng=pick(b,pre+"_lng",pre+"_lon",pre+"_longitude");
            if(lat!=null||lng!=null)return point(obj("lat",lat,"lng",lng));
        }
        if(type.equals("delivery")&&b.get("delivery_address") instanceof Map<?,?> address&&address.containsKey("lat"))return point(address);
        Object fallback=a.get("point");if(fallback==null)throw bad("Supply "+type+" coordinates.");return point(fallback);
    }
    record Created(Map<String,Object> order,boolean fresh){}
    synchronized Created createOrder(Map<String,Object>a,Map<String,Object>b,String key){
        role(a,"customer","admin");
        if(key==null||key.isBlank()||key.length()>200)throw new ApiError(400,"IDEMPOTENCY_KEY_REQUIRED","Supply Idempotency-Key (1–200 characters).");
        Object requested=pick(b,"customer_id","customerId");String cid=requested==null?s(a,"id"):str(requested);
        if("customer".equals(a.get("role"))&&!cid.equals(a.get("id")))throw deny();
        String rest=str(pick(b,"restaurant_id","restaurantId"));Map<String,Object> customer=actor(cid,"customer"),restaurant=actor(rest,"restaurant");
        Map<String,Object> pickup=orderPoint(b,restaurant,"pickup"),delivery=orderPoint(b,customer,"delivery");
        List<?> raw=b.containsKey("items")?list(b.get("items")):List.of();if(raw.size()>100)throw bad("Too many items");
        List<Object> items=new ArrayList<>();long sum=0;boolean allPriced=!raw.isEmpty();
        for(Object v:raw){Map<String,Object> item=map(v);Object qty=pick(item,"quantity","qty");long q=qty==null?1:lng(qty);if(q<1||q>100)throw bad("Invalid item quantity");
            Object price=pick(item,"price","unit_price","amount");Long minor=price==null?null:cents(price);if(minor==null)allPriced=false;else sum=Math.addExact(sum,Math.multiplyExact(q,minor));
            Map<String,Object> normalized=obj("quantity",q);if(item.get("name")!=null)normalized.put("name",str(item.get("name")));if(item.get("item_id")!=null)normalized.put("item_id",str(item.get("item_id")));if(minor!=null)normalized.put("price",BigDecimal.valueOf(minor,2));items.add(normalized);
        }
        Object total=pick(b,"total","amount","total_amount");if(total==null&&!allPriced)throw bad("Provide total or priced items.");long amount=total==null?sum:cents(total);
        long promised=b.containsKey("promised_minutes")?n(b,"promised_minutes"):35;if(promised<1||promised>180)throw bad("Invalid promised_minutes");
        String identity=cid+"\u0000"+key,fingerprint=Crypto.sha(stringify(obj("customer_id",cid,"restaurant_id",rest,"items",items,"total_cents",amount,"pickup",pickup,"delivery",delivery,"promised_minutes",promised)));
        Map<String,Object> old=keys.get(identity);
        if(old!=null){if(!fingerprint.equals(old.get("fingerprint")))throw conflict("IDEMPOTENCY_CONFLICT","Key used for a different order.");return new Created(publicOrder(order(s(old,"order_id"))),false);}
        long t=now();String oid=id();
        Map<String,Object> o=obj("id",oid,"status","PLACED","customer_id",cid,"restaurant_id",rest,"rider_id",null,"paid",false,"total_cents",amount,"items",items,"pickup",pickup,"delivery",delivery,"created_at",t,"updated_at",t,"promised_at",t+promised*60000,"assigned_at",null);
        commit(List.of(ev("order",oid,o),ev("key",identity,obj("fingerprint",fingerprint,"order_id",oid))));
        return new Created(publicOrder(o),true);
    }
    static Map<String,Object> publicOrder(Map<String,Object> o){
        Map<String,Object> out=new LinkedHashMap<>(o);out.remove("total_cents");out.put("total",BigDecimal.valueOf(n(o,"total_cents"),2));out.put("payment_status",yes(o,"paid")?"PAID":"PENDING");return out;
    }
    synchronized Map<String,Object> readOrder(Map<String,Object>a,String oid){return publicOrder(visible(a,oid));}
    synchronized Map<String,Object> status(Map<String,Object>a,String oid,String next){
        next=next.toUpperCase(Locale.ROOT).replace("CANCELED","CANCELLED");
        Map<String,Object> o=visible(a,oid);String current=s(o,"status");
        switch(next){
            case "ACCEPTED","READY" -> role(a,"restaurant","admin");
            case "PICKED_UP","DELIVERED" -> {role(a,"rider","admin");if(o.get("rider_id")==null)throw conflict("RIDER_REQUIRED","Rider assignment required.");}
            case "CANCELLED" -> {role(a,"customer","restaurant","admin");if("customer".equals(a.get("role"))&&!Set.of("PLACED","CANCELLED").contains(current))throw conflict("CANCELLATION_NOT_ALLOWED","Customer may cancel before acceptance.");}
            case "PLACED" -> {}
            default -> throw bad("Unknown order status");
        }
        if(current.equals(next))return publicOrder(o);
        boolean legal=switch(current){case "PLACED"->Set.of("ACCEPTED","CANCELLED").contains(next);case "ACCEPTED"->Set.of("READY","CANCELLED").contains(next);case "READY"->Set.of("PICKED_UP","CANCELLED").contains(next);case "PICKED_UP"->next.equals("DELIVERED");default->false;};
        if(!legal)throw conflict("ILLEGAL_TRANSITION","Cannot transition from "+current+" to "+next);
        if(next.equals("ACCEPTED")&&!yes(o,"paid"))throw conflict("PAYMENT_REQUIRED","Payment must succeed first.");
        long t=now();Map<String,Object> updated=copy(o,"status",next,"updated_at",t);List<Object> tx=new ArrayList<>();tx.add(ev("order",oid,updated));
        if(next.equals("READY"))tx.add(ev("job",oid,t));
        if(Set.of("DELIVERED","CANCELLED").contains(next)){tx.add(ev("job",oid,null));String offerId=pendingOrder.get(oid);if(offerId!=null)tx.add(ev("offer",offerId,copy(offers.get(offerId),"state","CANCELLED")));}
        commit(tx);return publicOrder(updated);
    }
    synchronized Map<String,Object> location(Map<String,Object>a,String rid,Map<String,Object> p){
        riderAccess(a,rid);actor(rid,"rider");Map<String,Object> x=point(p);long t=now();geo.upsert(rid,d(x,"lat"),d(x,"lng"),t);revision++;notifyAll();return obj("id",rid,"lat",x.get("lat"),"lng",x.get("lng"),"timestamp",t,"online",true);
    }
    int active(String rid){return getSet(activeByRider,rid).size();}
    int reserved(String rid,long t,String excluding){int count=0;for(String fid:getSet(pendingByRider,rid)){Map<String,Object> f=offers.get(fid);if(!fid.equals(excluding)&&n(f,"expires_at")>t)count++;}return count;}
    boolean online(String rid,long t){Geo.Point p=geo.points.get(rid);return p!=null&&p.seen()>t-config.offlineMs();}
    synchronized Map<String,Object> rider(Map<String,Object>a,String rid){
        riderAccess(a,rid);Map<String,Object> r=actor(rid,"rider");long t=now();int active=active(rid),reserved=reserved(rid,t,"");return obj("id",rid,"capacity",r.get("capacity"),"active_orders",active,"reserved_offers",reserved,"available_capacity",n(r,"capacity")-active-reserved,"online",online(rid,t),"location",locationJson(rid,t));
    }
    synchronized Map<String,Object> listOffers(Map<String,Object>a,String rid){
        riderAccess(a,rid);actor(rid,"rider");long t=now();List<Object> out=new ArrayList<>();
        for(String fid:getSet(pendingByRider,rid)){Map<String,Object> f=offers.get(fid);Map<String,Object> o=orders.get(s(f,"order_id"));
            if(n(f,"expires_at")>t&&"READY".equals(o.get("status"))&&o.get("rider_id")==null)out.add(obj("offer_id",fid,"order_id",f.get("order_id")));}
        return obj("offers",out);
    }
    synchronized Map<String,Object> accept(Map<String,Object>a,String rid,String fid){
        riderAccess(a,rid);Map<String,Object> r=actor(rid,"rider"),f=offers.get(fid);if(f==null||!rid.equals(f.get("rider_id")))throw missing("Offer");
        Map<String,Object> o=order(s(f,"order_id"));long t=now();
        if("ACCEPTED".equals(f.get("state"))&&rid.equals(o.get("rider_id")))return publicOrder(o);
        if("EXPIRED".equals(f.get("state"))||n(f,"expires_at")<=t)throw conflict("OFFER_EXPIRED","Offer timed out.");
        if(!"PENDING".equals(f.get("state"))||!"READY".equals(o.get("status"))||o.get("rider_id")!=null)throw conflict("OFFER_UNAVAILABLE","Offer no longer available.");
        if(!online(rid,t))throw conflict("RIDER_OFFLINE","Send a fresh location.");
        if(active(rid)+reserved(rid,t,fid)>=n(r,"capacity"))throw conflict("CAPACITY_EXCEEDED","Rider at capacity.");
        Map<String,Object> next=copy(o,"rider_id",rid,"assigned_at",t,"updated_at",t);String oid=s(o,"id");
        commit(List.of(ev("offer",fid,copy(f,"state","ACCEPTED","accepted_at",t)),ev("order",oid,next),ev("job",oid,null)));
        return publicOrder(next);
    }
    synchronized int dispatch(){
        int processed=0;long t=now();
        while(processed<50&&!due.isEmpty()&&due.peek().due()<=t){
            Job j=due.poll();if(!Objects.equals(jobs.get(j.order),j.due))continue;processed++;
            try{
                Map<String,Object> o=order(j.order);
                if(!"READY".equals(o.get("status"))||o.get("rider_id")!=null){commit(List.of(ev("job",j.order,null)));continue;}
                List<Object> tx=new ArrayList<>();String oldId=pendingOrder.get(j.order);
                if(oldId!=null){
                    Map<String,Object> old=offers.get(oldId);long expiry=n(old,"expires_at");
                    if(expiry>t){commit(List.of(ev("job",j.order,expiry)));continue;}
                    tx.add(ev("offer",oldId,copy(old,"state","EXPIRED")));
                }
                Map<String,Object> p=map(o.get("pickup"));double lat=d(p,"lat"),lng=d(p,"lng");String best=null;double min=Double.POSITIVE_INFINITY;
                Set<String> tried=new HashSet<>();for(String fid:getSet(attemptsByOrder,j.order)){Map<String,Object> f=offers.get(fid);if(n(f,"created_at")>t-Math.max(90000,3*config.offerMs()))tried.add(s(f,"rider_id"));}
                for(String rid:geo.candidates(lat,lng,config.radiusKm())){
                    Map<String,Object> r=actors.get(rid);if(r==null||tried.contains(rid)||!online(rid,t)||active(rid)+reserved(rid,t,"")>=n(r,"capacity"))continue;
                    Geo.Point point=geo.points.get(rid);double dist=Geo.distance(lat,lng,point.lat(),point.lng());
                    if(dist<=config.radiusKm()&&(dist<min||dist==min&&(best==null||rid.compareTo(best)<0))){min=dist;best=rid;}
                }
                long dueAt=t+2000;
                if(best!=null){
                    String fid=id();long expiry=t+config.offerMs();Map<String,Object> f=obj("id",fid,"order_id",j.order,"rider_id",best,"state","PENDING","created_at",t,"expires_at",expiry);
                    tx.add(ev("offer",fid,f));dueAt=expiry;
                }
                tx.add(ev("job",j.order,dueAt));commit(tx);
            }catch(RuntimeException e){if(jobs.containsKey(j.order))due.add(j);throw e;}
            t=now();
        }return processed;
    }
    synchronized Map<String,Object> payment(byte[] raw,String signature){
        try{
            if(signature==null)throw new IllegalArgumentException();String[] pieces=signature.split(",");if(pieces.length!=2)throw new IllegalArgumentException();
            Map<String,String> sig=new HashMap<>();for(String piece:pieces){String[] parts=piece.trim().split("=",2);if(parts.length!=2||sig.put(parts[0],parts[1])!=null)throw new IllegalArgumentException();}
            long t=Long.parseLong(sig.get("t"));if(Math.abs(now()/1000-t)>300)throw new IllegalArgumentException();
            byte[] prefix=(sig.get("t")+".").getBytes(UTF_8);byte[] bytes=Arrays.copyOf(prefix,prefix.length+raw.length);System.arraycopy(raw,0,bytes,prefix.length,raw.length);
            if(!MessageDigest.isEqual(Crypto.hmac(config.paymentSecret(),bytes),HexFormat.of().parseHex(sig.get("v1"))))throw new IllegalArgumentException();
        }catch(Exception e){throw new ApiError(401,"INVALID_SIGNATURE","Invalid or expired webhook signature.");}
        Map<String,Object> b=map(parse(new String(raw,UTF_8)));String eid=s(b,"id");if(eid.isBlank()||eid.length()>180)throw bad("Invalid event ID");
        if(!"payment.succeeded".equals(b.get("type")))throw bad("Unsupported payment event.");Map<String,Object> data=map(b.get("data"));Map<String,Object> o=order(s(data,"order_id"));String oid=s(o,"id");
        if(payments.containsKey(eid))throw conflict("WEBHOOK_REPLAY","Payment event already processed.");
        long amount=cents(data.get("amount"));if(amount!=n(o,"total_cents"))throw conflict("AMOUNT_MISMATCH","Payment amount does not match order.");
        if(yes(o,"paid"))throw conflict("ALREADY_PAID","Order already paid.");
        if("CANCELLED".equals(o.get("status")))throw conflict("ORDER_CANCELLED","Order cancelled.");
        commit(List.of(ev("payment",eid,obj("order_id",oid,"amount_cents",amount)),ev("order",oid,copy(o,"paid",true,"updated_at",now()))));
        return obj("received",true,"order_id",oid,"payment_status","PAID");
    }
    Map<String,Object> locationJson(String rid,long t){
        Geo.Point p=geo.points.get(rid);return p==null?null:obj("lat",p.lat(),"lng",p.lng(),"timestamp",p.seen(),"online",online(rid,t));
    }
    record Stop(String order,String type,double lat,double lng){}
    record Plan(List<Stop> stops,double distance){}
    static double routeDistance(double lat,double lng,List<Stop> stops){double total=0;for(Stop s:stops){total+=Geo.distance(lat,lng,s.lat,s.lng);lat=s.lat;lng=s.lng;}return total;}
    static boolean canVisit(Stop stop,List<Stop> remaining){return stop.type.equals("PICKUP")||remaining.stream().noneMatch(s->s.order.equals(stop.order)&&s.type.equals("PICKUP"));}
    static Plan exact(double lat,double lng,List<Stop> remaining){
        if(remaining.isEmpty())return new Plan(List.of(),0);
        Plan best=null;
        for(Stop s:remaining){if(!canVisit(s,remaining))continue;List<Stop> rest=new ArrayList<>(remaining);rest.remove(s);Plan tail=exact(s.lat,s.lng,rest);
            double distance=Geo.distance(lat,lng,s.lat,s.lng)+tail.distance;
            if(best==null||distance<best.distance){List<Stop> path=new ArrayList<>();path.add(s);path.addAll(tail.stops);best=new Plan(path,distance);}
        }return best;
    }
    Map<String,Object> route(String rid,long t){
        List<Stop> stops=new ArrayList<>();Set<String> ids=getSet(activeByRider,rid);
        if(!online(rid,t))return obj("rider_id",rid,"stops",List.of(),"online",false,"batched",ids.size()>1,"order_count",ids.size(),"eta_seconds",null);
        Geo.Point p=geo.points.get(rid);for(String oid:ids){Map<String,Object> o=order(oid);
            if("READY".equals(o.get("status"))){Map<String,Object> loc=map(o.get("pickup"));stops.add(new Stop(oid,"PICKUP",d(loc,"lat"),d(loc,"lng")));}
            Map<String,Object> loc=map(o.get("delivery"));stops.add(new Stop(oid,"DELIVERY",d(loc,"lat"),d(loc,"lng")));
        }
        List<Stop> sequence;
        if(stops.size()<=4)sequence=exact(p.lat(),p.lng(),stops).stops;
        else{sequence=new ArrayList<>();double lat=p.lat(),lng=p.lng();while(!stops.isEmpty()){Stop best=null;double min=Double.MAX_VALUE;for(Stop s:stops)if(canVisit(s,stops)){double dist=Geo.distance(lat,lng,s.lat,s.lng);if(dist<min){best=s;min=dist;}}
            sequence.add(best);stops.remove(best);lat=best.lat;lng=best.lng;}}
        double lat=p.lat(),lng=p.lng(),distance=0,seconds=0;List<Object> result=new ArrayList<>();
        for(Stop s:sequence){double leg=Geo.distance(lat,lng,s.lat,s.lng);distance+=leg;seconds+=leg*1.25/22*3600;if(s.type.equals("PICKUP"))seconds+=60;lat=s.lat;lng=s.lng;result.add(obj("order_id",s.order,"type",s.type,"lat",lat,"lng",lng,"distance_km",Math.round(distance*1000)/1000.0,"eta_seconds",(long)Math.ceil(seconds)));}
        return obj("rider_id",rid,"stops",result,"online",true,"batched",ids.size()>1,"order_count",ids.size(),"eta_seconds",(long)Math.ceil(seconds),"distance_km",distance);
    }
    synchronized Map<String,Object> riderRoute(Map<String,Object>a,String rid){riderAccess(a,rid);actor(rid,"rider");return route(rid,now());}
    synchronized Map<String,Object> tracking(Map<String,Object>a,String oid){
        Map<String,Object> o=visible(a,oid);String rid=opt(o,"rider_id"),status=s(o,"status");long t=now();
        Map<String,Object> loc=rid==null?null:locationJson(rid,t);Long eta=null;Double dist=null;
        if(status.equals("DELIVERED")){eta=0L;dist=0.0;}
        else if(rid!=null&&online(rid,t)&&Set.of("READY","PICKED_UP").contains(status)){
            for(Object v:list(route(rid,t).get("stops"))){Map<String,Object> stop=map(v);if(oid.equals(stop.get("order_id"))&&"DELIVERY".equals(stop.get("type"))){eta=n(stop,"eta_seconds");dist=d(stop,"distance_km");break;}}
        }
        return obj("order_id",oid,"status",status,"payment_status",yes(o,"paid")?"PAID":"PENDING","rider_id",rid,"rider_location",loc,"location",loc,"rider_online",rid==null?null:online(rid,t),"eta_seconds",eta,"eta_minutes",eta==null?null:eta/60.0,"eta",eta,"distance_km",dist,"promised_at",o.get("promised_at"),"updated_at",o.get("updated_at"));
    }
    synchronized Map<String,Object> support(Map<String,Object>a,Map<String,Object> b,SupportAI.Intent intent){
        String question=str(pick(b,"question","message","query"));if(question.isBlank()||question.length()>1000)throw bad("Invalid question");
        String oid=opt(b,"order_id");
        if(oid==null&&"customer".equals(a.get("role")))oid=getSet(customerOrders,s(a,"id")).stream().max(Comparator.comparingLong(x->n(order(x),"created_at"))).orElse(null);
        if(oid==null)throw bad("Provide order_id");Map<String,Object> o=visible(a,oid),track=tracking(a,oid);
        Map<String,Object> delay=classify(o,track);String status=s(o,"status");
        String answer="Your order is "+status+". "+delay.get("reason");
        if(intent.kind().equals("delay")&&!Set.of("DELIVERED","CANCELLED").contains(status))answer+=Boolean.TRUE.equals(delay.get("late"))?" It is overdue or projected to miss the promised time.":" It is not currently confirmed late.";
        if(!Set.of("DELIVERED","CANCELLED").contains(status))answer+=track.get("eta_seconds")==null?" A reliable ETA is not available yet.":" Estimated time remaining: about "+Math.max(1,Math.round(n(track,"eta_seconds")/60.0))+" minute(s).";
        return obj("answer",answer,"order_id",oid,"status",status,"eta_seconds",track.get("eta_seconds"),"rider_location",track.get("rider_location"),"delay_reason",delay.get("code"),"delay",delay,"grounded",true,"tool_calls",List.of(obj("name","get_order_context","order_id",oid),obj("name","classify_delay","result",delay.get("code"))),"mode",intent.mode());
    }
    Map<String,Object> classify(Map<String,Object> o,Map<String,Object> tr){
        String status=s(o,"status"),code,reason;
        if(status.equals("DELIVERED")){code="DELIVERED";reason="Delivery is complete.";}
        else if(status.equals("CANCELLED")){code="CANCELLED";reason="Order was cancelled.";}
        else if(!yes(o,"paid")){code="PAYMENT_PENDING";reason="Payment has not succeeded.";}
        else if(status.equals("PLACED")){code="AWAITING_RESTAURANT";reason="Restaurant has not yet accepted.";}
        else if(status.equals("ACCEPTED")){code="FOOD_PREPARATION";reason="Restaurant has accepted but food is not ready.";}
        else if(o.get("rider_id")==null){
            String fid=pendingOrder.get(s(o,"id"));boolean pending=fid!=null&&n(offers.get(fid),"expires_at")>now();code=pending?"AWAITING_RIDER_ACCEPTANCE":"AWAITING_DISPATCH";reason=pending?"An offer is pending rider acceptance.":"Food is ready but no rider is assigned.";
        }else if(!Boolean.TRUE.equals(tr.get("rider_online"))){code="RIDER_LOCATION_STALE";reason="Recent rider location is unavailable.";}
        else if(status.equals("READY")){code="RIDER_EN_ROUTE_TO_PICKUP";reason="Rider assigned, pickup not recorded.";}
        else {code="IN_TRANSIT";reason="Rider picked up the order; delivery is not recorded.";}
        long t=now();boolean terminal=Set.of("DELIVERED","CANCELLED").contains(status);boolean late=!terminal&&(t>n(o,"promised_at")||tr.get("eta_seconds")!=null&&t+n(tr,"eta_seconds")*1000>n(o,"promised_at"));
        return obj("code",code,"reason",reason,"late",late,"is_late",late,"is_overdue",!terminal&&t>n(o,"promised_at"));
    }
    synchronized Map<String,Object> ops(Map<String,Object>a){role(a,"admin");List<Object> list=new ArrayList<>();orders.values().stream().filter(o->!Set.of("DELIVERED","CANCELLED").contains(o.get("status"))).sorted(Comparator.comparingLong(o->n(o,"promised_at"))).limit(500).forEach(o->{Map<String,Object> tr=tracking(a,s(o,"id"));list.add(copy(classify(o,tr),"order_id",o.get("id"),"status",o.get("status")));});return obj("orders",list);}
    synchronized Map<String,Object> health(){return obj("status",journalFailed?"degraded":"ok","worker",journalFailed?"unavailable":"running","queue_depth",jobs.size(),"orders",orders.size());}
    public synchronized void close()throws IOException{journal.close();}
}
