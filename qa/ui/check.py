from pathlib import Path
import subprocess, tempfile, xml.etree.ElementTree as ET

here = Path(__file__).resolve().parent
main = here.parents[1] / 'app/src/main'
src = main / 'java/com/dubbo/cast'
import os, sys
sys.path.insert(0, str(here.parents[1] / 'qa'))
from toolchain import java_tool, android_jar
bin_dir = Path(java_tool('javac')).parent
android = android_jar()
activity = (src/'MainActivity.java').read_text(encoding='utf8')
assert 'SsdpServer.localIp()' not in activity and 'CastService.readyAddress()' in activity, 'Discovery must use actual service readiness'
assert 'Renderer.I.detachListener(this)' in activity and 'Renderer.I.release()' not in activity
assert 'surface.setVisibility(View.GONE)' not in activity
assert 'CastUiPolicy.tick(' in activity and 'CastUiPolicy.seekable(' in activity
assert 'CastUiPolicy.thumbX(' in (src/'SeekProgressView.java').read_text(encoding='utf8')
overlay = activity.split('private void showOverlayBriefly()',1)[1].split('ui.postDelayed(hideOverlay',1)[0]
assert 'PlaybackState.PAUSED_PLAYBACK.equals(lastState)' in overlay and 'ended' in overlay and 'lastError.isEmpty()' in overlay, 'Hide paused/ended overlay but retain errors'
assert 'Renderer.I.detachSurface(holder.getSurface())' in activity
with tempfile.TemporaryDirectory(dir=here) as tmp:
    out = Path(tmp)
    def compile_java(*files):
        subprocess.run([bin_dir/'javac.exe', '--release','8','-encoding','UTF-8','-cp',android,'-d',out,*files],check=True)
    compile_java(src/'CastUiPolicy.java',here/'UiTest.java')
    subprocess.run([bin_dir/'java.exe','-ea','-cp',out,'com.dubbo.cast.UiTest'],check=True)
    fields = ''.join('static int '+x.attrib['name']+';' for x in ET.parse(main/'res/values/strings.xml').getroot().findall('string'))
    (out/'R.java').write_text('package com.dubbo.cast; class R { static class string {'+fields+'}}')
    # Compile against the agreed interfaces while service and renderer are being developed independently.
    (out/'Contracts.java').write_text('''package com.dubbo.cast;
import android.content.Context;
class BootDiag { static void record(Context c,String s){} }
class AppConfig { static void migrate(Context c){} static String friendlyName(Context c){return null;} }
class CastService {static String readyAddress(){return null;}}
class WebServer {static String fmt(long t){return null;}}
abstract class Renderer {static Renderer I; interface Listener {void onChanged(); void onPlayRequested(String title);}
abstract void setListener(Listener l); abstract void detachListener(Listener l); abstract void setSurface(android.view.Surface s); abstract void detachSurface(android.view.Surface s);
abstract String getTitle(); abstract String getState(); abstract String getUri(); abstract String getLastError();
abstract boolean isLive(); abstract long getPositionMs(); abstract long getDurationMs(); abstract void clear(); abstract void play(); abstract void pause(); abstract void seek(long t);}
''')
    compile_java(*out.glob('*.java'),src/'PlaybackState.java',src/'MainActivity.java',src/'SeekProgressView.java',*src.glob('CastUi*.java'))
    # Optional cross-module check after parallel edits to Relay etc. have landed.
    import sys
    if '--integration' in sys.argv:
        compile_java(out/'R.java', *src.glob('*.java'))
    print('UI contracts and Java 8 compilation passed')
