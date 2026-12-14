from pathlib import Path
from tempfile import TemporaryDirectory
from subprocess import run
import os, sys

here = Path(__file__).resolve().parent
root = here.parents[1]
sys.path.insert(0, str(root / 'qa'))
from toolchain import java_tool, android_jar
bin = Path(java_tool('javac')).parent
src = root / 'app/src/main/java/com/dubbo/cast'
real = [src / 'Renderer.java', *src.glob('Playback*.java')]
stubs = {
'Looper': '''package android.os;
public class Looper {
 static final Looper main = new Looper(); static final Thread owner = Thread.currentThread();
 public static Looper getMainLooper(){return main;}
 public static Looper myLooper(){return Thread.currentThread()==owner?main:null;}
}''',
'SystemClock': '''package android.os;
public class SystemClock { public static long uptimeMillis(){return Handler.now;} }''',
'Handler': '''package android.os;
import java.util.*;
public class Handler {
 static long now; static TreeMap<Long,List<Runnable>> q = new TreeMap<>();
 public Handler(Looper l){}
 public boolean post(Runnable r){return postDelayed(r,0);}
 public boolean postDelayed(Runnable r,long d){q.computeIfAbsent(now+d,k->new ArrayList<>()).add(r);return true;}
 public void removeCallbacks(Runnable r){for(List<Runnable> list:q.values()) list.removeIf(x->x==r);}
 public static void tick(long d){long end=now+d;while(!q.isEmpty()&&q.firstKey()<=end){now=q.firstKey();for(Runnable r:q.pollFirstEntry().getValue())r.run();}now=end;}
}''',
'Surface': '''package android.view;
public class Surface { public boolean valid=true; public boolean isValid(){return valid;} }''',
'MediaPlayer': '''package android.media;
import android.view.Surface;
public class MediaPlayer {
 public interface OnPreparedListener{void onPrepared(MediaPlayer p);}
 public interface OnCompletionListener{void onCompletion(MediaPlayer p);}
 public interface OnErrorListener{boolean onError(MediaPlayer p,int w,int e);}
 public interface OnSeekCompleteListener{void onSeekComplete(MediaPlayer p);}
 public interface OnBufferingUpdateListener{void onBufferingUpdate(MediaPlayer p,int n);}
 public OnPreparedListener ready; public OnCompletionListener done; public OnErrorListener err; public OnSeekCompleteListener sought;
 public void setOnPreparedListener(OnPreparedListener r){ready=r;}
 public void setOnCompletionListener(OnCompletionListener r){done=r;}
 public void setOnErrorListener(OnErrorListener r){err=r;}
 public void setOnSeekCompleteListener(OnSeekCompleteListener r){sought=r;}
 public void setOnBufferingUpdateListener(OnBufferingUpdateListener r){}
 public static MediaPlayer last; public static int count; public String src; public boolean released,bad; public int starts,pos,duration=90000;
 public MediaPlayer(){last=this;count++;}
 public void setSurface(Surface s){if(bad)throw new IllegalStateException();}
 public void setDataSource(String s){src=s;if(s.contains("secret"))throw new IllegalArgumentException(s);}
 public void prepareAsync(){} public void setVolume(float a,float b){} public void start(){starts++;} public void pause(){} public void stop(){} public void reset(){} public void release(){released=true;}
 public void seekTo(int n){pos=n;} public int getDuration(){return duration;}
 public int getCurrentPosition(){if(android.os.Looper.myLooper()==null)throw new AssertionError("worker read");return pos;}
}''',
'Relay': '''package com.dubbo.cast;
class Relay { static Relay i=new Relay(); static int refresh; static Relay get(){return i;} String wrap(String s){return s;} boolean isLiveUri(String s){return s.equals("live");} void refreshLive(String s){refresh++;} }
class Background { static java.util.concurrent.ExecutorService single(String n){return null;} }
class Xml { static String unesc(String s){return s;} }'''
}
with TemporaryDirectory(dir=here) as tmp:
    tmp = Path(tmp)
    for name, text in stubs.items():
        (tmp / (name+'.java')).write_text(text, encoding='utf8')
    compile = [bin/'javac', '-encoding','UTF-8','-d',tmp]
    run(compile+['--release','8',*real,*tmp.glob('*.java'),here/'PlaybackTest.java'],check=True)
    run([bin/'java','-cp',tmp,'com.dubbo.cast.PlaybackTest'],check=True)
    run(compile+['--release','8','-classpath',android_jar(),*real,tmp/'Relay.java'],check=True)
    print('Android compile OK')
