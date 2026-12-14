package com.dubbo.cast;
import java.io.*;
import java.net.*;
import java.util.concurrent.*;
import java.util.*;

public class ServiceTest {
    static int port;
    static List<String> failures = new ArrayList<>();
    static void check(boolean ok, String name) { if (!ok) failures.add(name); }
    static String read(Socket socket) throws Exception {
        socket.setSoTimeout(3000);
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        InputStream in = socket.getInputStream();
        for (int c; (c=in.read())!=-1;) bytes.write(c);
        return bytes.toString("UTF-8");
    }
    static String request(String request) throws Exception {
        try(Socket s=new Socket("127.0.0.1",port)) {
            s.getOutputStream().write((request+"\r\n\r\n").getBytes("UTF-8"));
            s.shutdownOutput();
            return read(s);
        }
    }
    static String header(String text,String name) {
        for(String line:text.split("\r\n")) if(line.startsWith(name+": "))return line.substring(name.length()+2);
        return "";
    }
    public static void main(String[] args) throws Exception {
        try(ServerSocket free=new ServerSocket(0)){port=free.getLocalPort();}
        WebServer w=new WebServer("test","uuid:test",port);
        try(ServerSocket cb=new ServerSocket(0,5,InetAddress.getByName("127.0.0.1"))) {
            cb.setSoTimeout(3000);
            w.start(); port=w.getPort();
            String post="POST /control/AVTransport HTTP/1.1\r\nSOAPAction: #Play\r\nContent-Length: ";
            check(request(post+"1048576").startsWith("HTTP/1.1 413"),"oversize");
            for(String len:new String[]{"-1","abc","10","0\r\nContent-Length: 0"})check(request(post+len).startsWith("HTTP/1.1 400"),"bad length "+len);
            check(Renderer.I.plays==0,"partial dispatch");
            check(request(post+"0").contains("PlayResponse") && Renderer.I.plays==1,"control");
            check(request("GET /desc.xml HTTP/1.1").contains("uuid:test"),"device");
            check(!request("GET / HTTP/1.1").contains("SECRET")&&!request("GET /lastpl HTTP/1.1").contains("SECRET"),"redaction");
            check(request("GET / HTTP/1.1\r\nX: "+new String(new char[9000]).replace('\0','x')).startsWith("HTTP/1.1 431"),"header");
            Relay.lastVariant="720p@1800k fit";
            Relay.segLog="#7 stream bytes=512 total=26ms\n#8 AES bytes=800 total=31ms\nstream bytes=0 total=0ms"
                    +"\n#10 AES bytes=1 total=2ms SECRET\n#11 stream?token=SECRET\n#12 title bytes=1 total=2ms\n#13 AES bytes=１２ total=2ms";
            String state=request("GET /state HTTP/1.1");
            check(state.contains("\nvariant=720p@1800k fit\n"),"variant");
            check(state.contains("\nseglog=#7 stream bytes=512 total=26ms ;; #8 AES bytes=800 total=31ms ;; stream bytes=0 total=0ms\n")&&!state.contains("SECRET"),"segment allowlist");
            Relay.lastVariant="?@5000k fallback";
            check(request("GET /state HTTP/1.1").contains("\nvariant=?@5000k fallback\n"),"fallback");
            Relay.lastVariant="720p@1800k fit\nSECRET";
            state=request("GET /state HTTP/1.1");
            check(state.contains("\nvariant=\n")&&!state.contains("SECRET"),"variant injection");
            Relay.cancelHits=4;
            check(request("GET /state HTTP/1.1").contains(" fail:0 cancel:4\n"),"separate player cancellations");
            Relay.playlistHits=2; Relay.segmentHits=9;
            Relay.lastPlText="#EXTM3U\r\n#EXT-X-KEY:URI=SECRET\r\n#EXTINF:3,SECRET\r\nhttps://host/?q=#EXT-X-MEDIA-SEQUENCE:8\n#EXT-X-MEDIA-SEQUENCE:21?SECRET";
            String counts="playlists=2 segments=9";
            check(request("GET /lastpl HTTP/1.1").split("\r\n\r\n",2)[1].equals(counts),"invalid sequence");
            Relay.lastPlText+="\r\n#EXT-X-MEDIA-SEQUENCE:4294967296\r\nSECRET";
            check(request("GET /lastpl HTTP/1.1").split("\r\n\r\n",2)[1].equals(counts+"\n#EXT-X-MEDIA-SEQUENCE:4294967296"),"live sequence only");
            String sub="SUBSCRIBE /event/AVTransport HTTP/1.1\r\n";
            String sid=header(request(sub+"CALLBACK: <http://127.0.0.1:"+cb.getLocalPort()+"/>") ,"SID");
            try(Socket event=cb.accept()){check(header(read(event),"SEQ").equals("0"),"initial");}
            String renew=sub+"SID: "+sid+"\r\nTIMEOUT: Second-1";
            check(!sid.isEmpty() && sid.equals(header(request(renew),"SID")),"renew");
            w.notifyAvt();
            try(Socket event=cb.accept()){check(header(read(event),"SEQ").equals("1"),"sequence");}
            Thread.sleep(1100);
            check(!w.hasAvtSubscribers() && request(renew).startsWith("HTTP/1.1 412"),"expired");
            check(((ThreadPoolExecutor)Background.io()).getMaximumPoolSize()<32,"bounded io");
            String fresh=header(request(sub+"CALLBACK: <http://127.0.0.1:"+cb.getLocalPort()+"/>") ,"SID");
            try(Socket event=cb.accept()){check(header(read(event),"SEQ").equals("0"),"fresh");}
            java.lang.reflect.Field field=WebServer.class.getDeclaredField("events");
            field.setAccessible(true);
            ThreadPoolExecutor events=(ThreadPoolExecutor)field.get(w);
            CountDownLatch waiting=new CountDownLatch(1), resume=new CountDownLatch(1);
            events.execute(()->{ waiting.countDown(); try {resume.await();}catch(InterruptedException ignored){} });
            try {
                check(waiting.await(2,TimeUnit.SECONDS),"queue barrier");
                for(int i=0;i<1000;i++)w.notifyAvt();
                check(events.getQueue().size()==1,"coalescing");
                request("UNSUBSCRIBE /event/AVTransport HTTP/1.1\r\nSID: "+fresh);
                check(!w.hasAvtSubscribers() && events.getQueue().isEmpty(),"cancel");
            } finally {resume.countDown();}
            List<Socket> held=new ArrayList<>();
            try {
                for(int i=0;i<13;i++)held.add(new Socket("127.0.0.1",port));
                check(read(held.get(12)).isEmpty(),"reject closes socket");
                w.stop();
                for(Socket s:held)check(read(s).isEmpty(),"stop closes socket");
            } finally { for(Socket s:held)s.close(); }
        } finally {w.stop();}
        if(!failures.isEmpty())throw new AssertionError(failures);
        System.out.println("service checks passed");
    }
}
class Renderer {
    static final Renderer I=new Renderer(); int plays;
    void release(){} void setUiLauncher(Runnable r){} void setEventSink(Runnable r){}
    String getState(){return "PLAYING";} String getTitle(){return "SECRET";} String getLastError(){return "SECRET";}
    String getMetadata(){return "";} String getUri(){return "";} String getNextUri(){return "";} String getNextMetadata(){return "";}
    void play(){plays++;} void pause(){} void stop(){} void seek(long t){} void playNext(){}
    void setUri(String a,String b){} void setNext(String a,String b){} int getVolume(){return 50;} boolean isMute(){return false;}
    void setVolume(int v){} void setMute(boolean m){} long getPositionMs(){return 0;} long getDurationMs(){return 0;}
}
class AppConfig {static String friendlyName(Object c){return "";} static String udn(Object c){return "";}}
class MainActivity {}
class Relay {
    static void init(Object c){} static void shutdown(){}
    static String lastPlText="SECRET",lastError="SECRET",lastReq="SECRET",segLog="SECRET",lastVariant="SECRET",lastPath="SECRET";
    static int startCount,playlistHits,segmentHits,failHits,cancelHits; static int portOf(){return 0;}
}
class BootDiag {static String summary(){return "";} static void init(Object c){} static void record(Object c,String s){}}
class PlaybackState {static String PLAYING="PLAYING",PAUSED_PLAYBACK="PAUSED_PLAYBACK",STOPPED="STOPPED";}
