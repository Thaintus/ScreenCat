from pathlib import Path
import subprocess, tempfile, os
qa = Path(__file__).resolve().parent
src = qa.parents[1]/'app/src/main/java/com/dubbo/cast'
import sys
sys.path.insert(0, str(qa.parents[1] / 'qa'))
from toolchain import java_tool, android_jar
bin = Path(java_tool('javac')).parent
jar = android_jar()
files = [*src.glob('Relay*.java'), *src.glob('Hls*.java'), src/'PlaylistCache.java']
with tempfile.TemporaryDirectory(dir=qa) as d:
    compile = [bin/'javac.exe','-source','8','-target','8','-encoding','UTF-8','-d',d]
    subprocess.run(compile+['-cp',jar,*files,*qa.glob('*.java')],check=True)
    subprocess.run([bin/'java.exe','-Xmx48m','-Djava.io.tmpdir='+d,'-cp',d+os.pathsep+jar,'com.dubbo.cast.RelayTest'],check=True,timeout=45)
    subprocess.run(compile+['-bootclasspath',jar,*files],check=True)
