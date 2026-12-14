package com.dubbo.cast;
import android.media.MediaPlayer;
import android.view.Surface;
import static android.os.Handler.tick;
import static android.media.MediaPlayer.*;
import static com.dubbo.cast.PlaybackState.*;

public class PlaybackTest {
    static final Renderer r = Renderer.I;
    static int failed;
    static void check(boolean ok,String name) {
        if (!ok) { failed++; System.out.println("FAIL " + name); }
    }
    static MediaPlayer load(String uri) {
        r.setSurface(new Surface()); r.setUri(uri,""); tick(400);
        check(last.src.equals(uri),"load " + uri);
        return last;
    }
    static MediaPlayer ready(MediaPlayer p) { p.ready.onPrepared(p); tick(0); return p; }
    static void freeze(MediaPlayer p) {
        p.duration=0; ready(p); p.pos=1000; tick(1000); p.pos=2000; tick(26000);
    }
    public static void main(String[] args) throws Exception {
        r.setSurface(new Surface()); r.setUri("a",""); tick(399); check(count==0,"400ms guard");
        r.stop(); tick(1000); check(count==0 && STOPPED.equals(r.getState()),"Stop vs delayed prepare");
        MediaPlayer a=load("a"); r.stop(); tick(0); ready(a);
        check(a.starts==0 && STOPPED.equals(r.getState()),"late prepared");
        a=load("a"); r.stop(); ready(a);
        check(a.starts==0 && STOPPED.equals(r.getState()),"Stop ahead of queued prepared");
        a=ready(load("a")); a.err.onError(a,1,-1004); tick(0); r.stop(); tick(5000);
        check(last==a && STOPPED.equals(r.getState()),"Stop vs retry");
        a=ready(load("a")); r.setUri("b",""); a.done.onCompletion(a); tick(400);
        check(TRANSITIONING.equals(r.getState()),"queued completion after switch");
        MediaPlayer b=ready(last); a.err.onError(a,1,-1004); tick(4000);
        check(last==b && !b.released && PLAYING.equals(r.getState()),"late error");
        a=ready(load("a")); r.setSurface(null); r.setNext("b",""); r.playNext(); tick(0);
        check(a.released,"Next releases old without surface"); r.setSurface(new Surface()); tick(400);
        check(last.src.equals("b"),"Next rebind");
        a=ready(load("a")); a.pos=12000; r.pause(); tick(0); a.bad=true; r.setSurface(new Surface()); tick(400);
        if(last!=a) ready(last);
        check(PAUSED_PLAYBACK.equals(r.getState()) && last.pos==12000 && last.starts==0,"paused rebind");
        r.play(); tick(1000); check(last.pos==12000 && PLAYING.equals(r.getState()),"vod resume");
        a=ready(load("a")); a.pos=15000; tick(1000); a.err.onError(a,1,-1004); tick(4000); ready(last);
        check(last.pos==15000,"vod retry position");
        a=ready(load("a")); r.setNext("b",""); tick(0); a.done.onCompletion(a); tick(400);
        check(last.src.equals("b"),"auto next"); b=ready(last); b.done.onCompletion(b); tick(60000);
        check(!b.released && STOPPED.equals(r.getState()) && r.getUri().equals("b"),"hold last frame");
        r.stop(); tick(0); r.setSurface(new Surface()); tick(400); check(last==b,"surface after stop");
        a=ready(load("live")); int n=Relay.refresh; r.pause(); tick(50000); r.play(); tick(400);
        check(a.released && Relay.refresh>n,"live resume refresh");
        a=load("live"); a.duration=0; ready(a); tick(65000); check(last==a,"no clock");
        a.pos=1000; tick(1000); a.pos=2000; tick(1000); a.pos=0; tick(1000); a.pos=3000; tick(1000);
        check(last==a,"one zero"); r.seek(4000); tick(60000); check(last==a,"pending seek");
        a=load("live"); freeze(a); check(last!=a,"frozen live reconnect");
        b=last; freeze(b); check(last==b && b.released,"second cooldown"); tick(4000);
        check(last!=b,"second freeze reconnect"); n=count; freeze(last); tick(60000);
        check(count==n && STOPPED.equals(r.getState()),"retry bounded");
        a=load("live"); freeze(a); b=ready(last);
        for(int i=1;i<=25;i++){b.pos=i*1000;tick(1000);}
        b.err.onError(b,1,-1004); tick(4500); check(last!=b,"real motion restores first cooldown");
        a=load("a"); r.pause(); tick(0); ready(a); check(a.starts==0 && PAUSED_PLAYBACK.equals(r.getState()),"pause during prepare");
        r.play(); tick(400); ready(last); check(PLAYING.equals(r.getState()),"resume after cancelled prepare");
        a=load("a"); r.release(); tick(0); ready(a); r.setSurface(new Surface()); tick(60000);
        check(last==a && a.starts==0 && NO_MEDIA_PRESENT.equals(r.getState()),"release invalidation");
        int[] calls={0};
        Renderer.Listener one=new Renderer.Listener(){public void onChanged(){} public void onPlayRequested(String t){}};
        Renderer.Listener two=new Renderer.Listener(){public void onChanged(){calls[0]++;} public void onPlayRequested(String t){}};
        r.setListener(one); r.setListener(two); r.detachListener(one); r.setMute(true); tick(0);
        r.detachListener(two); r.setMute(false); tick(0); check(calls[0]==1,"detach owner");
        a=load("live"); tick(160000); check(last!=a && STOPPED.equals(r.getState()),"prepare timeout bounded");
        a=ready(load("a")); a.pos=1200; tick(60000); check(last==a,"frozen vod ignored");
        java.util.concurrent.FutureTask<Long> read=new java.util.concurrent.FutureTask<>(r::getPositionMs);
        new Thread(read).start(); check(read.get()==1200,"worker cache");
        a=load("https://host/channel.flv"); a.duration=-1; r.seek(5000); tick(0); ready(a);
        check(r.isLive() && a.pos==0,"unknown duration live drops queued seek");
        n=Relay.refresh; r.pause(); tick(0); r.play(); tick(400);
        check(a.released && Relay.refresh>n,"FLV resume at live edge");
        a=ready(load("live")); r.seek(6000); tick(0); check(a.pos==0,"ignore SOAP live seek");
        a=ready(load("a")); r.seek(5000); r.seek(9000); tick(6000);
        check(a.pos==9000,"missing seek callback drains queue");
        a.pos=12000; tick(6000); check(r.getPositionMs()==12000,"seek timeout resumes sampling");
        r.pause(); r.seek(2000); r.seek(3000); tick(6000); check(a.pos==3000,"paused seek timeout");
        a=load("https://host/movie?token=secret"); check(STOPPED.equals(r.getState()) && !r.getLastError().isEmpty() && !r.getLastError().contains("secret"),"redact init error");
        a=ready(load("a")); Surface old=new Surface(); r.setSurface(old); r.setSurface(new Surface());
        r.detachSurface(old); tick(1000);
        check(!a.released && PLAYING.equals(r.getState()),"obsolete surface destruction");
        if(failed!=0)throw new AssertionError(failed); System.out.println("Playback checks OK");
    }
}
