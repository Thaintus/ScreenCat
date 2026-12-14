from pathlib import Path
from tempfile import TemporaryDirectory
from subprocess import run
qa = Path(__file__).resolve().parent
root = qa.parents[1]
import os, sys
sys.path.insert(0, str(root / 'qa'))
from toolchain import java_tool, android_jar
bin = Path(java_tool('javac')).parent
src = root / 'app/src/main/java/com/dubbo/cast'
jar = android_jar()
with TemporaryDirectory(dir=qa) as out:
    files = [src / (f+'.java') for f in 'Background WebServer Xml SsdpServer'.split()]
    run([bin/'javac.exe','--release','8','-encoding','UTF-8','-cp',jar,'-d',out,*files,qa/'ServiceTest.java'],check=True)
    run([bin/'java.exe','-cp',out,'com.dubbo.cast.ServiceTest'],check=True,timeout=30)
    service = (src/'CastService.java').read_text(encoding='utf-8')
    for contract in ['static String readyAddress()', 'Relay.shutdown()', 'Renderer.I.release()', 'setUiLauncher(null)', 'setEventSink(null)', 'unregisterReceiver(']:
        assert contract in service, contract
    assert service.index('if (!started) {', service.index('onStartCommand(')) < service.index('Relay.init(this)')
    diag = (src/'BootDiag.java').read_text(encoding='utf-8')
    assert '.apply();' in diag and '.commit();' in diag
    # Compile actual production collaborators, retaining only the resource-dependent Activity stub.
    production = [f for f in src.glob('*.java') if f.name != 'MainActivity.java']
    run([bin/'javac.exe','--release','8','-encoding','UTF-8','-cp',jar+';'+out,'-d',out,*production],check=True)
