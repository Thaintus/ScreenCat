"""Opt-in TV test with a private, silent local origin. Does not install or change TV settings."""
from http import server as web
import argparse, contextlib, html, os, re, secrets, socket, statistics
import subprocess, threading, time, urllib.request as http, xml.etree.ElementTree as ET
from pathlib import Path
from urllib.parse import urlsplit

parser = argparse.ArgumentParser()
parser.add_argument('--tv', required=True)
parser.add_argument('--adb', required=True)
parser.add_argument('--media', type=Path, required=True)
parser.add_argument('--case', choices=['baseline', 'live', 'vod', 'full', 'aes', 'weak'], required=True)
parser.add_argument('--replace-session', action='store_true')
args = parser.parse_args()
if not __debug__:
    raise SystemExit('Run without -O')
tv = args.tv
with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as probe:
    probe.connect((tv, 49200))
    host = probe.getsockname()[0]
opener = http.build_opener(http.ProxyHandler({}))
base = 'http://' + tv + ':49200'
prefix = '/' + secrets.token_hex(10) + '/'
media = args.media.resolve()
clock = time.monotonic
signal = threading.Event()
requests, events = [], []

def adb(cmd):
    return subprocess.check_output([args.adb, '-s', tv + ':5555', 'shell', cmd], stdin=subprocess.DEVNULL, timeout=10).decode('utf8','replace').replace('\r','')

def key(code):
    assert 'com.dubbo.cast/' in re.search(r'mResumedActivity:.*',adb('dumpsys activity activities')).group()
    adb('input keyevent '+str(code))

def status():
    with opener.open(base+'/state',timeout=4) as result:
        return dict(x.split('=',1) for x in result.read().decode().splitlines() if '=' in x)

def until(test, seconds, why):
    end=clock()+seconds
    while True:
        value=test()
        if value: return value
        if clock()>=end: raise AssertionError(why + ' state='+status()['state'])
        signal.wait(.24)

def discover():
    with socket.socket(socket.AF_INET,socket.SOCK_DGRAM) as s:
        s.bind((host,0)); s.settimeout(5)
        s.sendto(b'M-SEARCH * HTTP/1.1\r\nHOST: 239.255.255.250:1900\r\nMAN: "ssdp:discover"\r\nMX: 1\r\nST: urn:schemas-upnp-org:device:MediaRenderer:1\r\n\r\n',('239.255.255.250',1900))
        end=clock()+6
        while clock()<end:
            data,addr=s.recvfrom(8192)
            if addr[0]==tv and (base+'/desc.xml').encode() in data:
                with opener.open(base+'/desc.xml',timeout=4) as r: assert b'LocalCast' in r.read()
                print('SSDP + description OK'); return
    raise AssertionError('discovery')

def soap(action, extra=''):
    service='urn:schemas-upnp-org:service:AVTransport:1'
    payload=('<s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/"><s:Body>'
             f'<u:{action} xmlns:u="{service}"><InstanceID>0</InstanceID>{extra}</u:{action}>'
             '</s:Body></s:Envelope>')
    req=http.Request(base+'/control/AVTransport',payload.encode(),{'Content-Type':'text/xml; charset="utf-8"','SOAPAction':f'"{service}#{action}"'})
    with opener.open(req,timeout=6) as r:
        return {v.tag.split('}')[-1]:v.text or '' for v in ET.fromstring(r.read()).iter()}

def pos():
    t=soap('GetPositionInfo')['RelTime']; h,m,s=map(int,t.split(':'));return h*3600+m*60+s

def sample():
    info=adb('cat /proc/msp/win0100')
    timestamp=clock()
    info+=adb('dumpsys meminfo com.dubbo.cast')
    def val(pattern,radix=10):
        return int(re.search(pattern,info).group(1),radix)
    return (timestamp,val(r'FrameIndex\s*:\s*0x([\da-fA-F]+)',16),val(r'SrcPTS/PTS\s*:\s*0x([\da-fA-F]+)',16),val(r'TOTAL\s+(\d+)'))

class Origin(web.BaseHTTPRequestHandler):
    def log_message(self,*a): pass
    def do_NOTIFY(self):
        if self.client_address[0]!=tv or self.path!=prefix+'notify':return self.send_error(404)
        body=self.rfile.read(min(int(self.headers['Content-Length']),262144))
        state=re.search('TransportState val="([A-Z_]+)"',html.unescape(body.decode()))
        events.append((int(self.headers['SEQ']),state.group(1) if state else '?'))
        self.send_response(200);self.end_headers()
    def do_HEAD(self): self.do_GET()
    def do_GET(self):
        path=urlsplit(self.path).path
        if self.client_address[0]!=tv or not path.startswith(prefix):return self.send_error(404)
        name=path[len(prefix):]; kind='application/vnd.apple.mpegurl'; number=None
        if name=='master.m3u8':
            data=b'#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=15000000,RESOLUTION=3840x2160\ntoo-high.m3u8\n#EXT-X-STREAM-INF:AVERAGE-BANDWIDTH=5500000,BANDWIDTH=8500000,RESOLUTION=1920x1080\nstream/live.m3u8\n'
        elif name in ('stream/live.m3u8','live.m3u8'):
            number=min(52,int((clock()-self.server.start_at)/2))
            data=('#EXTM3U\n#EXT-X-VERSION:3\n#EXT-X-TARGETDURATION:2\n#EXT-X-MEDIA-SEQUENCE:%d\n'%number+''.join('#EXTINF:2.000,\nseg%03d.ts\n'%i for i in range(number,number+6))).encode()
        elif name=='aes.m3u8':
            data=('#EXTM3U\n#EXT-X-VERSION:3\n#EXT-X-TARGETDURATION:2\n#EXT-X-MEDIA-SEQUENCE:0\n#EXT-X-KEY:METHOD=AES-128,URI="key"\n'+''.join('#EXTINF:2.000,\nenc%03d.ts\n'%i for i in range(12))+'#EXT-X-ENDLIST\n').encode()
        elif name=='key':data=self.server.test_key; kind='application/octet-stream'
        elif name=='vod.mp4':data=(media/name).read_bytes();kind='video/mp4'
        elif re.fullmatch(r'(?:stream/)?(?:seg|enc)\d{3}\.ts',name):
            i=int(name[-6:-3]); kind='video/mp2t';data=(media/'stream'/('seg%03d.ts'%i)).read_bytes()
            if name.startswith('enc'):
                from cryptography.hazmat.primitives.ciphers import Cipher,algorithms,modes
                pad=16-len(data)%16; c=Cipher(algorithms.AES(self.server.test_key),modes.CBC(i.to_bytes(16,'big'))).encryptor()
                data=c.update(data+bytes([pad])*pad)+c.finalize()
            if self.server.weak and i>=6 and not self.server.injected:
                self.server.injected=i;return self.send_error(503)
        else: return self.send_error(404)
        rng=self.headers.get('Range'); requests.append((name,number,rng))
        size=len(data);a,b=0,size-1
        if rng:
            m=re.fullmatch(r'bytes=(\d+)-(\d*)',rng)
            if not m or int(m[1])>=size:return self.send_error(416)
            a=int(m[1]); b=min(b,int(m[2] or b));self.send_response(206);self.send_header('Content-Range',f'bytes {a}-{b}/{size}')
        else:self.send_response(200)
        self.send_header('Content-Length',str(b-a+1));self.send_header('Accept-Ranges','bytes');self.send_header('Content-Type',kind);self.end_headers()
        if self.command!='HEAD':
            with contextlib.suppress(ConnectionResetError,BrokenPipeError):self.wfile.write(memoryview(data)[a:b+1])

def play(path,title='本地投屏 · 流畅度测试',queue=False):
    url=origin+path; tag='Next' if queue else 'Current';meta=html.escape('<DIDL-Lite><item><dc:title>'+title+'</dc:title></item></DIDL-Lite>')
    soap('Set'+('Next' if queue else '')+'AVTransportURI',f'<{tag}URI>{html.escape(url)}</{tag}URI><{tag}URIMetaData>{meta}</{tag}URIMetaData>')
    if not queue:
        soap('Play','<Speed>1</Speed>');until(lambda:soap('GetMediaInfo')['CurrentURI']==url and status()['state']=='PLAYING',18,'start '+path)
    return url

def back():
    if soap('GetMediaInfo')['CurrentURI'].startswith(origin):
        key(4);until(lambda:status()['state']=='NO_MEDIA_PRESENT',5,'Back')

def measure(n):
    until(lambda:pos()>=2,10,'first frames'); t=clock(); rows=[]
    for i in range(n+1):
        signal.wait(max(0,t+i*2-clock())); row=sample();s=status(); rows.append(row)
        assert s['state']=='PLAYING',s['state']
    elapsed=rows[-1][0]-rows[0][0]; diff=rows[-1][1]-rows[0][1]; flat=sum(a[1]==b[1] for a,b in zip(rows,rows[1:]))
    print('seconds %.2f frames %d fps %.2f stalled_windows %d/%d PTS_delta %d ms median_PSS %.0f KiB peak %d KiB'%(elapsed,diff,diff/elapsed,flat,n,rows[-1][2]-rows[0][2],statistics.median(x[3] for x in rows),max(x[3] for x in rows)),s.get('variant'),s.get('hits','').split(' last:')[0])
    assert not flat and diff/elapsed>50 and rows[-1][2]-rows[0][2]>elapsed*850,'stalled'

def live(baseline=False,weak=False):
    requests.clear();server.start_at=clock();server.weak=weak;server.injected=None
    play('live.m3u8' if baseline or not weak else 'master.m3u8');measure(16 if not weak else 10)
    if weak:
        print('503 once at segment',server.injected);assert server.injected is not None
        assert any(x.endswith('seg%03d.ts'%server.injected) for x,_,_ in requests)
        assert '1080p@8500k' in status()['variant']
    elif not baseline:
        before=max(n for _,n,_ in requests if n is not None);soap('Pause');until(lambda:status()['state']=='PAUSED_PLAYBACK',4,'pause live')
        signal.wait(max(0,server.start_at+2*(before+3)-clock()));mark=len(requests);soap('Play','<Speed>1</Speed>')
        until(lambda:status()['state']=='PLAYING' and any(n is not None and n>=before+3 for _,n,_ in requests[mark:]) and any(x.endswith('.ts') for x,_,_ in requests[mark:]) and pos()>=2,16,'live resume')
        print('live window',before,'->',max(n for _,n,_ in requests[mark:] if n is not None))
    back();server.weak=False

def subscribe(method,headers):
    with opener.open(http.Request(base+'/event/AVTransport',method=method,headers=headers),timeout=6) as r:return r.headers.get('SID')

def vod():
    sid=subscribe('SUBSCRIBE',{'CALLBACK':'<'+origin+'notify>','NT':'upnp:event','TIMEOUT':'Second-120'})
    try:
        until(lambda:events,5,'initial notify');assert sid and subscribe('SUBSCRIBE',{'SID':sid,'TIMEOUT':'Second-120'})==sid
        play('vod.mp4?episode=1');until(lambda:pos()>=3,10,'VOD');key(23);until(lambda:status()['state']=='PAUSED_PLAYBACK',4,'OK pause');a=pos();signal.wait(2);assert abs(pos()-a)<=1
        key(23);until(lambda:pos()>=a+2,6,'resume')
        a=pos();key(22);until(lambda:pos()>=a+3,4,'seek right')
        # Ignore the optimistic seek target. Read after the decoder lands, before pressing left.
        signal.wait(2.2);b=pos();assert b>=a+3,(a,b)
        key(21);signal.wait(1.25);c=pos();print('VOD pause, resume, right, left',a,b,c)
        assert c<=b-1,('seek left',b,c)
        assert any(x=='vod.mp4' and rng for x,_,rng in requests),'no MP4 Range'
        second=play('vod.mp4?episode=2','第二集',True);until(lambda:soap('GetMediaInfo')['NextURI']==second,3,'enqueue')
        seek='<Unit>REL_TIME</Unit><Target>00:00:47</Target>';soap('Seek',seek)
        until(lambda:soap('GetMediaInfo')['CurrentURI']==second and status()['state']=='PLAYING' and pos()>=1,18,'auto next')
        soap('Seek',seek);until(lambda:status()['state']=='STOPPED',15,'end');signal.wait(3)
        assert pos()>=50 and soap('GetMediaInfo')['CurrentURI']==second and status()['state']=='STOPPED','hold frame'
        assert [x for x,_ in events]==list(range(len(events))) and any(y=='PAUSED_PLAYBACK' for _,y in events),events
        print('auto-next, end hold, GENA renewal + sequence OK',pos(),len(events));back()
    finally: subscribe('UNSUBSCRIBE',{'SID':sid})

if not (media/'stream/seg057.ts').is_file() or not (media/'vod.mp4').is_file():raise SystemExit('Need silent 2s HLS and 52s MP4 fixtures')
assert 'VIDAA_TV' in adb('getprop ro.product.model')
assert args.replace_session or not soap('GetMediaInfo')['CurrentURI'],'existing session, leave untouched'
discover()
with web.ThreadingHTTPServer((host,8030), Origin) as server:
    origin='http://%s:%d%s'%(host,server.server_port,prefix);server.test_key=os.urandom(16);server.weak=False
    threading.Thread(target=server.serve_forever,daemon=True).start()
    try:
        if args.case in ('live','baseline','full'): live(args.case=='baseline')
        if args.case in ('weak','full'): live(weak=True)
        if args.case in ('vod','full'):vod()
        if args.case in ('aes','full'):
            play('aes.m3u8');measure(5);print('AES-128 OK');back()
        final=status()
        print('End state:',final['state'],final['hits'].split(' last:')[0])
        assert final['state']=='NO_MEDIA_PRESENT'
        if args.case=='full':
            assert 'fail:0 cancel:' in final['hits'] and final['relayError']=='false' and final['error']=='false', 'unexpected transfer failure'
            assert final['avtSubscribers']=='false', 'subscription leak'
        print('PASS',args.case)
    finally:
        try:back()
        finally:server.shutdown()
