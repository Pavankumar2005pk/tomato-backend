package tomato;
import java.util.*;

final class Geo {
    record Point(double lat,double lng,long seen){}
    private static final double CELL=.01;
    final Map<String,Point> points=new HashMap<>();
    final Map<Long,Set<String>> grid=new HashMap<>();
    static int y(double v){return Math.min(17999,Math.max(0,(int)Math.floor((v+90)/CELL)));}
    static int x(double v){return Math.min(35999,Math.max(0,(int)Math.floor((v+180)/CELL)));}
    static long key(int a,int b){return ((long)a<<32)|(b&0xffffffffL);}
    void upsert(String id,double lat,double lng,long now){
        Point old=points.put(id,new Point(lat,lng,now));
        if(old!=null){long k=key(y(old.lat),x(old.lng));Set<String> set=grid.get(k);if(set!=null){set.remove(id);if(set.isEmpty())grid.remove(k);}}
        grid.computeIfAbsent(key(y(lat),x(lng)),k->new HashSet<>()).add(id);
    }
    Set<String> candidates(double lat,double lng,double radius){
        double dlat=Math.toDegrees(radius/6371.0088);
        double dlng=Math.toDegrees(Math.asin(Math.min(1,Math.sin(radius/6371.0088)/Math.max(.000001,Math.abs(Math.cos(Math.toRadians(lat)))))));
        if(lat+dlat>=90||lat-dlat<=-90||dlng>10)return new HashSet<>(points.keySet());
        Set<String> ids=new HashSet<>();int lo=y(lat-dlat),hi=y(lat+dlat);
        int left=(int)Math.floor((lng-dlng+180)/CELL),right=(int)Math.floor((lng+dlng+180)/CELL);
        for(int a=lo;a<=hi;a++)for(int b=left;b<=right;b++){Set<String> set=grid.get(key(a,Math.floorMod(b,36000)));if(set!=null)ids.addAll(set);}
        return ids;
    }
    static double distance(double a,double b,double c,double d){
        double la=Math.toRadians(c-a),lo=Math.toRadians(d-b);
        double h=Math.pow(Math.sin(la/2),2)+Math.cos(Math.toRadians(a))*Math.cos(Math.toRadians(c))*Math.pow(Math.sin(lo/2),2);
        return 12742.0176*Math.asin(Math.sqrt(Math.min(1,Math.max(0,h))));
    }
}
