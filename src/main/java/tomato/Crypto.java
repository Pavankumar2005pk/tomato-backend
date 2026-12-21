package tomato;

import javax.crypto.Mac;
import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.SecretKeySpec;
import javax.crypto.spec.PBEKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.*;
import java.util.*;
import static tomato.Json.*;

public final class Crypto {
    private static final Base64.Encoder B64=Base64.getUrlEncoder().withoutPadding();
    private static final Base64.Decoder DEC=Base64.getUrlDecoder();
    public static byte[] hmac(String secret, byte[] data){
        try { Mac mac=Mac.getInstance("HmacSHA256");mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8),"HmacSHA256"));return mac.doFinal(data);}
        catch(GeneralSecurityException e){throw new IllegalStateException(e);}
    }
    public static String sha(String x){
        try{return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(x.getBytes(StandardCharsets.UTF_8)));}
        catch(GeneralSecurityException e){throw new IllegalStateException(e);}
    }
    static String part(Object x){return B64.encodeToString(stringify(x).getBytes(StandardCharsets.UTF_8));}
    public static String token(String id,String role,String secret){
        long now=System.currentTimeMillis()/1000;
        String body=part(obj("alg","HS256","typ","JWT"))+"."+part(obj("sub",id,"role",role,"iss","tomato","aud","tomato-api","iat",now,"exp",now+45L*86400));
        return body+"."+B64.encodeToString(hmac(secret,body.getBytes(StandardCharsets.US_ASCII)));
    }
    public static Map<String,Object> verify(String token,String secret){
        try{
            String[] a=token.split("\\.",-1);if(a.length!=3)throw new IllegalArgumentException();
            if(!MessageDigest.isEqual(DEC.decode(a[2]),hmac(secret,(a[0]+"."+a[1]).getBytes(StandardCharsets.US_ASCII))))throw new IllegalArgumentException();
            Map<String,Object> head=map(parse(new String(DEC.decode(a[0]),StandardCharsets.UTF_8)));
            Map<String,Object> claims=map(parse(new String(DEC.decode(a[1]),StandardCharsets.UTF_8)));
            long now=System.currentTimeMillis()/1000;
            if(!"HS256".equals(head.get("alg"))||!"tomato".equals(claims.get("iss"))||!"tomato-api".equals(claims.get("aud"))||
               lng(claims.get("exp"))<=now||lng(claims.get("iat"))>now+60)throw new IllegalArgumentException();
            return claims;
        }catch(Exception e){throw new ApiError(401,"INVALID_TOKEN","Invalid or expired bearer token.");}
    }
    public static String password(String pw){
        byte[] salt=new byte[16];new SecureRandom().nextBytes(salt);return HexFormat.of().formatHex(salt)+":"+derive(pw,salt);
    }
    static String derive(String pw,byte[] salt){
        try{return HexFormat.of().formatHex(SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(new PBEKeySpec(pw.toCharArray(),salt,210000,256)).getEncoded());}
        catch(GeneralSecurityException e){throw new IllegalStateException(e);}
    }
    public static boolean matches(String pw,String encoded){
        if(encoded==null)return false;
        try{String[] a=encoded.split(":",2);return MessageDigest.isEqual(a[1].getBytes(StandardCharsets.US_ASCII),derive(pw,HexFormat.of().parseHex(a[0])).getBytes(StandardCharsets.US_ASCII));}
        catch(Exception e){return false;}
    }
}
