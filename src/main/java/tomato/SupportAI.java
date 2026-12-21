package tomato;

import java.net.URI;
import java.net.http.*;
import java.time.Duration;
import java.util.*;
import static tomato.Json.*;

/** Optional model function selection. This model cannot access arbitrary data,
 * generate a factual status, execute code or select another order. */
final class SupportAI {
    record Intent(String kind,String mode){}
    static Intent resolve(String question){
        String lower=question.toLowerCase(Locale.ROOT);
        String fallback=List.of("late","delay","why","slow","long").stream().anyMatch(lower::contains)?"delay":"location";
        String key=System.getenv("AI_API_KEY");
        if(key==null||key.isBlank())return new Intent(fallback,"local_intent");
        try{
            Map<String,Object> tool=obj("type","function","function",obj("name","get_order_context",
                "description","Use authorized real order context and classify delays.",
                "parameters",obj("type","object","properties",obj("intent",obj("type","string","enum",List.of("location","delay"))),"required",List.of("intent"),"additionalProperties",false)));
            var payload=obj("model",Config.get("AI_MODEL","gpt-4.1-mini"),
                "messages",List.of(obj("role","system","content","Only select the support tool intent. Do not answer or make factual claims."),obj("role","user","content",question)),
                "tools",List.of(tool),"tool_choice",obj("type","function","function",obj("name","get_order_context")));
            String base=Config.get("AI_BASE_URL","https://api.openai.com/v1").replaceAll("/+$","");
            var req=HttpRequest.newBuilder(URI.create(base+"/chat/completions")).timeout(Duration.ofSeconds(5))
                .header("Content-Type","application/json").header("Authorization","Bearer "+key)
                .POST(HttpRequest.BodyPublishers.ofString(stringify(payload))).build();
            var res=HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build().send(req,HttpResponse.BodyHandlers.ofString());
            if(res.statusCode()/100!=2)return new Intent(fallback,"local_intent");
            Map<String,Object> choice=map(list(map(parse(res.body())).get("choices")).get(0));
            Map<String,Object> function=map(map(list(map(choice.get("message")).get("tool_calls")).get(0)).get("function"));
            String intent=str(map(parse(str(function.get("arguments")))).get("intent"));
            if("get_order_context".equals(function.get("name"))&&Set.of("location","delay").contains(intent))return new Intent(intent,"model_tool_call");
        }catch(Exception ignored){}
        return new Intent(fallback,"local_intent");
    }
}
