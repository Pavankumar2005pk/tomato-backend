package tomato;

import java.nio.file.Path;
import java.security.SecureRandom;
import java.util.HexFormat;

public record Config(int port, Path data, String jwtSecret, String paymentSecret, boolean eval,
                     long offerMs,long offlineMs,double radiusKm,boolean rateLimit) {
    public static Config env(){
        boolean eval=flag("ENABLE_EVAL",false)||flag("ENABLE_EVAL_ACTORS",false);
        String jwt=System.getenv("JWT_SECRET");String payment=System.getenv("PAYMENT_WEBHOOK_SECRET");
        if(flag("PRODUCTION",false)&&(jwt==null||jwt.length()<32||payment==null||payment.isBlank()))
            throw new IllegalArgumentException("PRODUCTION requires JWT_SECRET (32+ chars) and PAYMENT_WEBHOOK_SECRET");
        return new Config(Integer.parseInt(get("PORT","8000")),Path.of(get("DATABASE_PATH","data/tomato.journal")),
            jwt==null?secret():jwt,payment==null?(eval?"whsec_aiopen_r2_test":secret()):payment,
            eval,Long.parseLong(get("OFFER_SECONDS","30"))*1000,Long.parseLong(get("OFFLINE_SECONDS","60"))*1000,
            Double.parseDouble(get("DISPATCH_RADIUS_KM","8")),flag("RATE_LIMIT_ENABLED",true));
    }
    public static String get(String key,String def){return System.getenv().getOrDefault(key,def);}
    static boolean flag(String name,boolean def){return switch(get(name,Boolean.toString(def)).toLowerCase()){case "true","1","yes","on" -> true;default -> false;};}
    static String secret(){byte[] b=new byte[32];new SecureRandom().nextBytes(b);return HexFormat.of().formatHex(b);}
}
