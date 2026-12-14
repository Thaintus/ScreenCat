package com.dubbo.cast;
import java.net.*;
import java.io.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import javax.net.ssl.HttpsURLConnection;
import com.sun.net.httpserver.*;
import javax.crypto.*;
import javax.crypto.spec.*;

class Background { static final ExecutorService pool=Executors.newCachedThreadPool(); static ExecutorService io(){return pool;} }
public class RelayTest {
    static int failures;
    static final ConcurrentMap<String,AtomicInteger> hits=new ConcurrentHashMap<>();
    static int calls(String path){return hits.getOrDefault(path,new AtomicInteger()).get();}
    static AtomicInteger count=new AtomicInteger(), key=new AtomicInteger(), live=new AtomicInteger();
    static void check(boolean ok,String label){System.out.println((ok?"PASS ":"FAIL ")+label); if(!ok)failures++;}
    static String get(String url,String range,int code)throws Exception{
        HttpURLConnection c=(HttpURLConnection)new URL(url).openConnection();
        c.setReadTimeout(10000); if(range!=null)c.setRequestProperty("Range",range);
        try{
            check(c.getResponseCode()==code,"status "+code+" "+range);
            if(c.getResponseCode()>=400)return "";
            return new String(c.getInputStream().readAllBytes(),"UTF-8");
        }finally{c.disconnect();}
    }
    static String seg(String pl){for(String s:pl.split("\n"))if(s.startsWith("http"))return s; throw new AssertionError(pl);}
    static byte[] encrypt(int k)throws Exception{
        byte[] b=new byte[16];b[0]=(byte)k;
        Cipher c=Cipher.getInstance("AES/CBC/PKCS5Padding");
        c.init(Cipher.ENCRYPT_MODE,new SecretKeySpec(b,"AES"),new IvParameterSpec(new byte[16]));
        return c.doFinal("0123456789".getBytes());
    }
    static void serve(HttpExchange e)throws IOException{
        String path=e.getRequestURI().getPath(); String m="#EXTM3U\n"; byte[] b;
        int n=hits.computeIfAbsent(path,k->new AtomicInteger()).incrementAndGet();
        if(path.equals("/always.ts") || (path.startsWith("/retry") && n==1)){
            e.sendResponseHeaders(503,-1);e.close();return;
        }
        switch(path){
            case "/fit.m3u8": b=(m+"#EXT-X-STREAM-INF:BANDWIDTH=10000000,RESOLUTION=3840x1080\nwrong.m3u8\n#EXT-X-STREAM-INF:BANDWIDTH=11000000,CODECS=\"mp4a.40.2\"\nwrong.m3u8\n#EXT-X-STREAM-INF:BANDWIDTH=2000000,RESOLUTION=1280x720\nchoose\n").getBytes();break;
            case "/retry.m3u8": b=(m+"retry.ts?secret\n").getBytes();break;
            case "/encrypted.m3u8": b=(m+"#EXT-X-KEY:METHOD=AES-128,URI=\"retry.key\"\nretry.aes\n").getBytes();break;
            case "/retry.key": b=new byte[16];break;
            case "/retry.aes": try{b=encrypt(0);}catch(Exception ex){throw new IOException(ex);}break;
            case "/empty.ts": if(n==1){e.getResponseHeaders().add("Connection","close");e.sendResponseHeaders(200,9);e.close();return;} b="recovered".getBytes();break;
            case "/retry.ts": b=("bytes=2-4".equals(e.getRequestHeaders().getFirst("Range"))?"012345":"bad").getBytes();break;
            case "/master.m3u8":b=(m+"#EXT-X-STREAM-INF:AVERAGE-BANDWIDTH=100,BANDWIDTH=4000\nchoose\n#EXT-X-STREAM-INF:BANDWIDTH=2000\nwrong.m3u8\n").getBytes();break;
            case "/choose": e.getResponseHeaders().add("Location","/child/v.m3u8");e.sendResponseHeaders(302,-1);e.close();return;
            case "/child/v.m3u8": case "/wrong.m3u8": b=(m+"a.ts\n#EXT-X-ENDLIST\n").getBytes();break;
            case "/live.m3u8": b=(m+"#EXT-X-KEY:METHOD=AES-128,URI=\"k\"\n"+live.incrementAndGet()+".ts\n").getBytes();break;
            case "/k":b=new byte[16]; b[0]=(byte)key.incrementAndGet();break;
            case "/1.ts":case "/2.ts":count.incrementAndGet();try{b=encrypt(path.charAt(1)-48);}catch(Exception x){throw new IOException(x);} break;
            case "/bad.m3u8":b=(m+"missing.ts\n").getBytes();break;
            case "/tiny.mp4":
                if("bytes=2-4".equals(e.getRequestHeaders().getFirst("Range"))){
                    e.getResponseHeaders().add("Content-Range","bytes 2-4/6");
                    e.sendResponseHeaders(206,3);e.getResponseBody().write("234".getBytes());e.close();return;
                }
                b="012345".getBytes();break;
            case "/test.flv":e.sendResponseHeaders(200,0);e.getResponseBody().write("FLV".getBytes());e.close();return;
            case "/cut.ts": e.getResponseHeaders().add("Connection","close");e.sendResponseHeaders(200,100);e.getResponseBody().write("partial".getBytes());e.getResponseBody().flush();e.close();return;
            case "/large.ts":
                e.sendResponseHeaders(200,64*1024*1024);byte[] chunk=new byte[32768];
                for(int i=0;i<2048;i++)e.getResponseBody().write(chunk);e.close();return;
            case "/large.m3u8":b=(m+"large.ts\n").getBytes();break;
            case "/missing.mp4": case "/missing.ts": e.sendResponseHeaders(404,-1);e.close();return;
            default:b=path.getBytes();
        }
        e.sendResponseHeaders(200,b.length);e.getResponseBody().write(b);e.close();
    }
    // Fail a specific downstream operation synchronously, without racing TCP buffering.
    static void play(Relay relay,String url,int failAt)throws Exception{
        String request="GET "+new URL(url).getFile()+" HTTP/1.1\r\nRange: bytes=2-4\r\n\r\n";
        AtomicInteger ops=new AtomicInteger();
        Socket player=new Socket(){
            public InputStream getInputStream(){return new ByteArrayInputStream(request.getBytes());}
            public OutputStream getOutputStream(){return new OutputStream(){
                void step()throws IOException{if(ops.incrementAndGet()==failAt)throw new IOException("player closed");}
                public void write(int b)throws IOException{step();}
                public void write(byte[] b,int off,int len)throws IOException{step();}
                public void flush()throws IOException{step();}
            };}
        };
        java.lang.reflect.Method handle=Relay.class.getDeclaredMethod("handle",Socket.class);
        handle.setAccessible(true);
        handle.invoke(relay,player);
        if(failAt>0)check(ops.get()==failAt,"stop immediately on player disconnect "+failAt);
    }
    public static void main(String[] args){try{
        HttpServer h=HttpServer.create(new InetSocketAddress("127.0.0.1",0),10);h.createContext("/",RelayTest::serve); h.start();
        String root="http://127.0.0.1:"+h.getAddress().getPort();
        Object tls=HttpsURLConnection.getDefaultSSLSocketFactory();Relay r=Relay.get();r.start();
        check(tls==HttpsURLConnection.getDefaultSSLSocketFactory(),"unchanged global TLS");
        String mp4=r.wrap(root+"/tiny.mp4"), pl=r.wrap(root+"/wrong.m3u8");
        int before=Relay.failHits;
        for(int i=1;i<=4;i++)play(r,mp4,i);
        check(Relay.failHits==before && Relay.lastError.isEmpty() && calls("/tiny.mp4")==4 && Relay.lastReq.contains("bytes=2-4 -> 206"),"MP4 write/flush cancellation is not fetch failure or retry");
        play(r,Relay.localUrl(Relay.portOf(),root+"/missing.mp4"),0);
        check(Relay.failHits==before+1 && !Relay.lastError.isEmpty() && Relay.lastReq.contains("-> 502"),"real upstream failure counted once");
        String error=Relay.lastError;
        play(r,pl,3);
        check(Relay.failHits==before+1 && Relay.lastError.equals(error),"playlist cancellation preserves upstream error");
        check(Relay.cancelHits==5,"one cancellation per failed player write or flush");
        play(r,pl,0);
        check(Relay.lastError.isEmpty(),"healthy playlist clears stale error without wrap");
        String s=seg(get(r.wrap(root+"/master.m3u8"),null,200));
        check(get(s,null,200).equals("/child/a.ts"),"variant bandwidth and final base");
        String liveUrl=root+"/live.m3u8";String local=r.wrap(liveUrl);s=seg(get(local,null,200));
        final String aes=s;
        ExecutorService players=Executors.newFixedThreadPool(6);
        java.util.List<Future<String>> responses=new java.util.ArrayList<>();
        for(int i=0;i<6;i++) responses.add(players.submit(()->get(aes,"bytes=-3",206)));
        for(Future<String> f:responses) check(f.get().equals("789"),"suffix");
        players.shutdown();
        check(count.get()==1 && key.get()==1 && live.get()==1,"single-flight playlist and AES");
        check(Relay.lastVariant.isEmpty(),"variant reset");
        get(s,"bytes=99-",416);
        r.refreshLive(liveUrl);s=seg(get(local,null,200));
        check(get(s,null,200).equals("0123456789")&&key.get()==2,"rotating key");
        get(seg(get(r.wrap(root+"/bad.m3u8"),null,200)),"bytes=2-",502);
        check(get(r.wrap(root+"/test.flv"),null,200).equals("FLV"),"chunked FLV");
        check(get(r.wrap(root+"/tiny.mp4"),"bytes=2-4",206).equals("234"),"forward MP4 range");
        check(get(r.wrap(root+"/tiny.mp4"),"bytes=-2",206).equals("45"),"ignored MP4 range");
        String big=seg(get(r.wrap(root+"/large.m3u8"),null,200));
        try(InputStream in=new URL(big).openStream()){
            check(in.transferTo(OutputStream.nullOutputStream())==64L*1024*1024,"64MiB TS with 48MiB heap");
        }
        String first=r.wrap(root+"/wrong.m3u8?v=1");
        String oldSegment=seg(get(first,null,200));
        for(int i=2;i<=9;i++) get(r.wrap(root+"/wrong.m3u8?v="+i),null,200);
        String newSegment=seg(get(first,null,200));
        check(!oldSegment.equals(newSegment)&&get(newSegment,null,200).equals("/a.ts"),"evicted session regenerates playlist");
        int failuresBefore=Relay.failHits;
        check(get(r.wrap(root+"/cut.ts"),null,200).equals("partial") && Relay.failHits==failuresBefore+1 && !Relay.lastError.isEmpty(),"short stream detected once, no second response");
        check(Relay.cancelHits==5,"upstream truncation is not cancellation");
        play(r,mp4,0);
        check(Relay.lastError.isEmpty(),"healthy MP4 clears stale error without wrap");
        check(calls("/missing.ts")==1 && calls("/cut.ts")==1,"no retry 404 or committed body");
        check(get(seg(get(r.wrap(root+"/fit.m3u8"),null,200)),null,200).equals("/child/a.ts"),"fit video before wide and audio");
        get(r.wrap(root+"/always.ts"),null,502);check(calls("/always.ts")==2,"one retry only");
        check(get(r.wrap(root+"/empty.ts"),null,200).equals("recovered"),"EOF before body");
        String retry=get(Relay.localUrl(Relay.portOf(),root+"/retry.m3u8"),null,200);
        check(!retry.isEmpty() && get(seg(retry),"bytes=2-4",206).equals("234") && calls("/retry.m3u8")==2 && calls("/retry.ts")==2,"503 playlist and TS preserve Range");
        check(get(seg(get(r.wrap(root+"/encrypted.m3u8"),null,200)),"bytes=-3",206).equals("789") && calls("/retry.key")==2 && calls("/retry.aes")==2,"503 key and AES");
        // Content-Length may let the client finish before the relay records completion.
        long until=System.nanoTime()+TimeUnit.SECONDS.toNanos(1);
        while(!Relay.segLog.matches("(?s).*#0 AES bytes=3 total=[0-9]+ms") && System.nanoTime()<until) Thread.yield();
        String log=Relay.segLog;
        check(log.split("\n").length==8 && log.matches("(?s).*#0 stream bytes=3 total=[0-9]+ms\\n#0 AES bytes=3 total=[0-9]+ms") && !log.contains("secret")&&!log.contains("http"),"8 entries, downstream body bytes and elapsed, no URL");
        PlaylistCache cache=new PlaylistCache(); cache.put("vod","#EXTM3U\n#EXT-X-ENDLIST");
        java.lang.reflect.Field entries=PlaylistCache.class.getDeclaredField("entries");entries.setAccessible(true);
        Object entry=((java.util.Map<?,?>)entries.get(cache)).get("vod");
        java.lang.reflect.Field stored=entry.getClass().getDeclaredField("storedAt");stored.setAccessible(true);
        stored.setLong(entry,System.nanoTime()-TimeUnit.SECONDS.toNanos(65));
        check(cache.get("vod")==null&&!cache.isFresh("vod"),"VOD TTL");
        try(Socket open=new Socket("127.0.0.1",Relay.portOf())){
            open.setSoTimeout(1000); open.getOutputStream().write("GET ".getBytes());
            Relay.class.getDeclaredMethod("shutdown").invoke(null);check(Relay.portOf()==-1,"shutdown");
            try{check(open.getInputStream().read()==-1,"close sockets");}catch(SocketException closed){check(true,"reset sockets");}
        }
        check(new File(System.getProperty("java.io.tmpdir")).list((dir,name)->name.startsWith("cast-aes-")).length==0,"cache cleanup");
        check(Relay.get()!=r && Relay.get().start(),"restart"); Relay.shutdown();
        System.exit(failures==0?0:1);
    }catch(Throwable t){t.printStackTrace();System.exit(1);}}
}
