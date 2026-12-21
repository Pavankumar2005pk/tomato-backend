package tomato;

import java.math.BigDecimal;
import java.util.*;

/** Strict small JSON codec, used by the HTTP boundary and durable journal. */
public final class Json {
    private Json() {}
    public static Map<String,Object> obj(Object... entries) {
        Map<String,Object> m=new LinkedHashMap<>();
        for(int i=0;i<entries.length;i+=2) m.put((String)entries[i],entries[i+1]);
        return m;
    }
    @SuppressWarnings("unchecked")
    public static Map<String,Object> map(Object o) {
        if(!(o instanceof Map<?,?>)) throw new IllegalArgumentException("Expected an object");
        return (Map<String,Object>)o;
    }
    public static List<?> list(Object o) {
        if(!(o instanceof List<?> l)) throw new IllegalArgumentException("Expected an array");
        return l;
    }
    public static String str(Object o) {
        if(!(o instanceof String s)) throw new IllegalArgumentException("Expected a string");
        return s;
    }
    public static BigDecimal decimal(Object o) {
        if(o instanceof BigDecimal n) return n;
        if(o instanceof Number n) return new BigDecimal(n.toString());
        if(o instanceof String s) return new BigDecimal(s);
        throw new IllegalArgumentException("Expected a number");
    }
    public static long lng(Object o) { return decimal(o).longValueExact(); }
    public static double dbl(Object o) {
        double d=decimal(o).doubleValue(); if(!Double.isFinite(d)) throw new IllegalArgumentException("Invalid number"); return d;
    }
    public static Object parse(String text) {
        var p=new Parser(text); Object v=p.value(0); p.ws();
        if(p.i!=text.length()) throw p.bad(); return v;
    }
    public static String stringify(Object o) {
        StringBuilder b=new StringBuilder(); write(b,o); return b.toString();
    }
    private static void write(StringBuilder b,Object v) {
        if(v==null) b.append("null");
        else if(v instanceof String s) {
            b.append('"');
            for(int i=0;i<s.length();i++){
                char c=s.charAt(i);
                switch(c) {
                    case '"' -> b.append("\\\"");
                    case '\\' -> b.append("\\\\");
                    case '\n' -> b.append("\\n");
                    case '\r' -> b.append("\\r");
                    case '\t' -> b.append("\\t");
                    default -> { if(c<32) b.append(String.format("\\u%04x",(int)c)); else b.append(c); }
                }
            }
            b.append('"');
        } else if(v instanceof Boolean || v instanceof Number) {
            if(v instanceof Double d && !Double.isFinite(d)) throw new IllegalArgumentException("Non-finite number");
            b.append(v);
        } else if(v instanceof Map<?,?> m) {
            b.append('{'); boolean first=true;
            for(var e:m.entrySet()) {if(!first)b.append(',');first=false;write(b,e.getKey().toString());b.append(':');write(b,e.getValue());}
            b.append('}');
        } else if(v instanceof Iterable<?> a) {
            b.append('['); boolean first=true;
            for(Object item:a){if(!first)b.append(',');first=false;write(b,item);} b.append(']');
        } else throw new IllegalArgumentException("Unsupported JSON value");
    }
    static final class Parser {
        final String s; int i;
        Parser(String s){this.s=s;}
        IllegalArgumentException bad(){return new IllegalArgumentException("Invalid JSON at position "+i);}
        void ws(){while(i<s.length() && Character.isWhitespace(s.charAt(i)))i++;}
        boolean eat(char c){ws();if(i<s.length()&&s.charAt(i)==c){i++;return true;}return false;}
        Object value(int depth){
            if(depth>64)throw bad(); ws(); if(i>=s.length())throw bad();
            char c=s.charAt(i);
            if(c=='{'){
                i++; Map<String,Object> m=new LinkedHashMap<>();if(eat('}'))return m;
                do {ws();String k=string(); if(!eat(':')||m.containsKey(k))throw bad();m.put(k,value(depth+1));}while(eat(','));
                if(!eat('}'))throw bad();return m;
            }
            if(c=='['){
                i++;List<Object> a=new ArrayList<>();if(eat(']'))return a;
                do{a.add(value(depth+1));}while(eat(','));if(!eat(']'))throw bad();return a;
            }
            if(c=='"')return string();
            for(String t:List.of("true","false","null"))if(s.startsWith(t,i)){i+=t.length();return t.equals("null")?null:t.equals("true");}
            int start=i;if(c=='-')i++;
            if(i>=s.length())throw bad();
            if(s.charAt(i)=='0')i++;else {if(!Character.isDigit(s.charAt(i)))throw bad();while(i<s.length()&&Character.isDigit(s.charAt(i)))i++;}
            if(i<s.length()&&s.charAt(i)=='.'){i++;int a=i;while(i<s.length()&&Character.isDigit(s.charAt(i)))i++;if(i==a)throw bad();}
            if(i<s.length()&&(s.charAt(i)=='e'||s.charAt(i)=='E')){i++;if(i<s.length()&&(s.charAt(i)=='+'||s.charAt(i)=='-'))i++;int a=i;while(i<s.length()&&Character.isDigit(s.charAt(i)))i++;if(i==a)throw bad();}
            try{return new BigDecimal(s.substring(start,i));}catch(Exception e){throw bad();}
        }
        String string(){
            if(i>=s.length()||s.charAt(i++)!='"')throw bad();StringBuilder b=new StringBuilder();
            while(i<s.length()){
                char c=s.charAt(i++);if(c=='"')return b.toString();if(c<32)throw bad();
                if(c!='\\'){b.append(c);continue;}if(i>=s.length())throw bad();
                char e=s.charAt(i++);
                switch(e){
                    case '"','\\','/' -> b.append(e);
                    case 'b' -> b.append('\b');case 'f' -> b.append('\f');case 'n' -> b.append('\n');case 'r' -> b.append('\r');case 't' -> b.append('\t');
                    case 'u' -> {if(i+4>s.length())throw bad();try{b.append((char)Integer.parseInt(s.substring(i,i+4),16));}catch(NumberFormatException ex){throw bad();}i+=4;}
                    default -> throw bad();
                }
            }throw bad();
        }
    }
}
