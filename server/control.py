import socket
import http.client
import base64, hashlib, json, os, secrets, sqlite3, ssl, subprocess, threading, time
from pathlib import Path
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from contextlib import closing

def digest(s):
    return hashlib.sha256(s.encode()).hexdigest()

def db():
    return sqlite3.connect("devices.sqlite", timeout=10)

def peer(key, n):
    subprocess.run(["wg","set","wg0","peer",key,"allowed-ips",f"10.77.0.{n}/32"],check=True)

def setup():
    with closing(db()) as c, c:
        c.execute("CREATE TABLE IF NOT EXISTS devices(id INTEGER PRIMARY KEY, code TEXT UNIQUE, pub TEXT UNIQUE, disabled INT DEFAULT 0)")
        if "auth" not in [r[1] for r in c.execute("PRAGMA table_info(devices)")]:
            c.execute("ALTER TABLE devices ADD COLUMN auth TEXT")
        for n,k in c.execute("SELECT id,pub FROM devices WHERE pub IS NOT NULL AND disabled=0"):
            peer(k,n)

def activate(key,code,auth):
    if len(auth)!=43 or auth==code: raise ValueError()
    if len(base64.b64decode(key,validate=True))!=32 or len(code)!=43: raise ValueError()
    with closing(db()) as c, c:
        c.execute("BEGIN IMMEDIATE")
        row=c.execute("SELECT id,pub,auth FROM devices WHERE code=? AND disabled=0",(digest(code),)).fetchone()
        if not row or (row[1] and (row[1]!=key or row[2]!=digest(auth))): raise ValueError()
        n=row[0]
        c.execute("UPDATE devices SET pub=?,auth=? WHERE id=?",(key,digest(auth),n))
        peer(key,n)
        return {"ip":f"10.77.0.{n}","server":Path("server.pub").read_text().strip()}

# Separate store: no request bodies, tokens, addresses or exception messages.
EVENTS=set("APP THEME MODE SELECTION EMPTY START STOP GUARD FULL SPLIT PROBE SPLIT_PROBE ON RESTORED REVOKED ERROR OFF SPEED PATH_NONE PATH_UNVERIFIED PATH_VALIDATED PATH_UNKNOWN SPEED_BUSY PROBE_RESCUED SAMPLE_OK SAMPLE_SKIP BOOT_RETRY SAMPLE_LINK SAMPLE_DOWN SAMPLE_UP SAMPLE_CHECK SAMPLE_BUDGET PROBE_STALL".split())
NETWORK_EVENTS=set("NET_EDGE NET_ON NET_FAIL NET_RETRY NET_TICK NET_RESCUE NET_SAMPLE NET_END NET_PROBE".split())
NET_LIMITS=(5,5,5,3,4,1,1023,15,86400000,86400000,86400000,86400000,3,255,4)
PROBLEMS=set("NONE EMPTY TIMEOUT TLS CONNECT IO PERMISSION STATE INPUT NATIVE OTHER".split())
RETENTION=30*86400000

def events_db():
    c=sqlite3.connect("events.sqlite",timeout=3)
    c.execute("PRAGMA secure_delete=ON")
    c.execute("""CREATE TABLE IF NOT EXISTS events(
        device INTEGER, stamp INTEGER, event TEXT, problem TEXT, version INTEGER,
        sdk INTEGER, mode INTEGER, theme INTEGER,
        PRIMARY KEY(device,stamp,event,problem,version,sdk,mode,theme)) WITHOUT ROWID""")
    c.execute("""CREATE TABLE IF NOT EXISTS networks(
        device INTEGER, stamp INTEGER, event TEXT, version INTEGER, mode INTEGER,
        wifi INTEGER, cell INTEGER, other INTEGER, preferred INTEGER, level INTEGER,
        observed INTEGER, flags INTEGER, power INTEGER, duration INTEGER, asleep INTEGER,
        gap INTEGER, gap_sleep INTEGER, status INTEGER, attempts INTEGER, vpn INTEGER,
        PRIMARY KEY(device,stamp,event)) WITHOUT ROWID""")
    c.execute("""CREATE TABLE IF NOT EXISTS gateway(
        device INTEGER, bucket INTEGER, received INTEGER, replied INTEGER,
        PRIMARY KEY(device,bucket)) WITHOUT ROWID""")
    c.execute("CREATE INDEX IF NOT EXISTS gateway_time ON gateway(bucket)")
    c.execute("CREATE INDEX IF NOT EXISTS networks_time ON networks(stamp)")
    # Repeated packets are distinct observations. Phone upload retries,
    # by contrast, must be idempotent even with several events in one ms.
    c.execute("""CREATE TABLE IF NOT EXISTS probes(
        device INTEGER, stamp INTEGER, request_id INTEGER, send_us INTEGER, replied INTEGER)""")
    c.execute("CREATE INDEX IF NOT EXISTS probes_time ON probes(stamp)")
    c.execute("""CREATE TABLE IF NOT EXISTS traces(
        device INTEGER, stamp INTEGER, version INTEGER, mode INTEGER, kind INTEGER,
        request_id INTEGER, stage INTEGER, result INTEGER, duration INTEGER, detail1 INTEGER, detail2 INTEGER,
        PRIMARY KEY(stamp,device,request_id,kind,stage,result,version,mode,duration,detail1,detail2)) WITHOUT ROWID""")
    c.execute("""CREATE TABLE IF NOT EXISTS gateway_stats(
        stamp INTEGER PRIMARY KEY, span_ms INTEGER, rx_errors INTEGER, tx_dropped INTEGER,
        cpu_permille INTEGER, omitted INTEGER)""")
    return c

# Leave space for the VPN, compact fallback logs and unrelated services.
# Count used SQLite pages, since secure_delete leaves reusable pages behind.
DETAIL_BUDGET=4*1024**3
DISK_RESERVE=2*1024**3

def room(c):
    try:
        disk=os.statvfs(".")
        if disk.f_bavail*disk.f_frsize<DISK_RESERVE:return False
    except OSError:
        return False
    size=c.execute("PRAGMA page_size").fetchone()[0]
    pages=c.execute("PRAGMA page_count").fetchone()[0]
    free=c.execute("PRAGMA freelist_count").fetchone()[0]
    return (pages-free)*size<DETAIL_BUDGET

def prune(now):
    with closing(events_db()) as c, c:
        c.execute("DELETE FROM events WHERE stamp<=?",(now-RETENTION,))
        c.execute("DELETE FROM networks WHERE stamp<=?",(now-RETENTION,))
        c.execute("DELETE FROM gateway WHERE bucket<=?",(now-RETENTION,))
        c.execute("DELETE FROM probes WHERE stamp<=?",(now-RETENTION,))
        c.execute("DELETE FROM traces WHERE stamp<=?",(now-RETENTION,))
        c.execute("DELETE FROM gateway_stats WHERE stamp<=?",(now-RETENTION,))

# The private wg0 peer suffix maps to the device row. Keep only the random
# correlation number, never a nonce, address, payload or exception.
_guard=threading.Lock()
_counts={}
_packets=[]
_omitted=0
MAX_PACKETS=2048
_previous=None
_active_until=0

def count_health(address,replied,request_id=0,stamp=None,send_us=0):
    global _omitted
    prefix,_,suffix=address.rpartition(".")
    if prefix!="10.77.0" or not suffix.isdecimal() or not 2<=int(suffix)<=254:return
    if stamp is None:stamp=int(time.time()*1000)
    device=int(suffix)
    key=(device,stamp//10000*10000)
    with _guard:
        if len(_counts)>=2048 and key not in _counts:
            _omitted+=1
            return
        pair=_counts.setdefault(key,[0,0])
        pair[0]+=1
        pair[1]+=int(replied)
        if request_id:
            if len(_packets)<MAX_PACKETS:
                _packets.append((device,stamp,request_id,send_us,int(replied)))
            else:
                _omitted+=1

def counters():
    def wg(name):
        try:return int(Path("/sys/class/net/wg0/statistics",name).read_text())
        except (OSError,ValueError):return None
    try:
        with open("/proc/stat") as f:cpu=list(map(int,f.readline().split()[1:9]))
        total,idle=sum(cpu),cpu[3]+cpu[4]
    except (OSError,ValueError,IndexError):
        total=idle=None
    return (time.monotonic_ns()//1000000,wg("rx_errors"),wg("tx_dropped"),total,idle)

def changes(prev,now):
    if prev is None:return (0,None,None,None)
    def delta(i):
        if prev[i] is not None and now[i] is not None and now[i]>=prev[i]:
            return now[i]-prev[i]
    total,idle=delta(3),delta(4)
    cpu=round(1000*(total-idle)/total) if total and idle is not None and idle<=total else None
    return (delta(0),delta(1),delta(2),cpu)

def flush_health():
    global _counts,_packets,_omitted,_previous,_active_until
    with _guard:
        batch,_counts=_counts,{}
        packets,_packets=_packets,[]
        omitted,_omitted=_omitted,0
    # The single housekeeping thread samples the host even across a
    # temporary blackout. Never run filesystem or database I/O on wg0.
    sample=counters()
    diff=changes(_previous,sample)
    _previous=sample
    if batch:_active_until=sample[0]+300000
    if not batch and not omitted and sample[0]>=_active_until:return
    stamp=int(time.time()*1000)
    try:
        with closing(events_db()) as c, c:
            c.executemany("""INSERT INTO gateway VALUES(?,?,?,?)
                ON CONFLICT(device,bucket) DO UPDATE SET
                received=received+excluded.received, replied=replied+excluded.replied""",
                ((n,t,a,b) for (n,t),(a,b) in batch.items()))
            if packets:
                if room(c):c.executemany("INSERT INTO probes VALUES(?,?,?,?,?)",packets)
                else:omitted+=len(packets)
            c.execute("INSERT OR REPLACE INTO gateway_stats VALUES(?,?,?,?,?,?)",(stamp,*diff,omitted))
    except sqlite3.Error:
        # Keep counting after a storage fault. Surface missing observations
        # on the next successful write instead of implying a network loss.
        with _guard:_omitted+=omitted+sum(a for a,b in batch.values())
        raise

def housekeeping():
    tick=0
    while True:
        try: flush_health()
        except sqlite3.Error: pass
        if tick==0:
            try: prune(int(time.time()*1000))
            except sqlite3.Error: pass
        tick=(tick+1)%6
        time.sleep(10)

LONG_MAX=2**63-1
TRACE_LIMITS=(LONG_MAX,LONG_MAX,2,16,LONG_MAX,32,32,86400000,LONG_MAX,LONG_MAX)

def receive_traces(auth,body):
    with closing(db()) as c:
        row=c.execute("SELECT id FROM devices WHERE auth=? AND disabled=0 AND pub IS NOT NULL",(digest(auth),)).fetchone()
    if not row or type(body)!=dict or set(body)!={"rows"}:raise ValueError()
    items=body["rows"]
    if type(items)!=list or not 1<=len(items)<=64:raise ValueError()
    now=int(time.time()*1000)
    batch=[]
    for item in items:
        if type(item)!=list or len(item)!=len(TRACE_LIMITS):raise ValueError()
        if any(type(x)!=int or not 0<=x<=cap for x,cap in zip(item,TRACE_LIMITS)):raise ValueError()
        if item[1]<18 or item[3]==0:raise ValueError()
        if now-RETENTION<item[0]<=now+60000:batch.append((row[0],*item))
    if not batch:return True
    with closing(events_db()) as c, c:
        c.execute("BEGIN IMMEDIATE")
        if not room(c):return False
        c.executemany("INSERT OR IGNORE INTO traces VALUES(?,?,?,?,?,?,?,?,?,?,?)",batch)
    return True

def receive(auth,body):
    with closing(db()) as c:
        row=c.execute("SELECT id FROM devices WHERE auth=? AND disabled=0 AND pub IS NOT NULL",(digest(auth),)).fetchone()
    if not row or type(body)!=dict or set(body)!={"events"}: raise ValueError()
    items=body["events"]
    if type(items)!=list or not 1<=len(items)<=32: raise ValueError()
    now=int(time.time()*1000)
    batch=[]
    networks=[]
    for item in items:
        if type(item)!=list or len(item) not in (7,8): raise ValueError()
        stamp,event,problem,version,sdk,mode,theme=item[:7]
        if not all(type(v)==int for v in (stamp,version,sdk,mode,theme)): raise ValueError()
        if type(event)!=str or type(problem)!=str: raise ValueError()
        if len(item)==8:
            if event not in NETWORK_EVENTS or problem!="NONE" or version<17: raise ValueError()
            values=item[7]
            if type(values)!=list or len(values)!=len(NET_LIMITS): raise ValueError()
            if any(type(x)!=int or not 0<=x<=cap for x,cap in zip(values,NET_LIMITS)): raise ValueError()
            if values[9]>values[8] or values[11]>values[10]: raise ValueError()
        elif event not in EVENTS or problem not in PROBLEMS: raise ValueError()
        if not (1<=version<=100000 and 29<=sdk<=100 and 0<=mode<=2 and 0<=theme<=19): raise ValueError()
        if stamp<=now-RETENTION or stamp>now+60000: continue
        if len(item)==8:
            networks.append((row[0],min(now,stamp),event,version,mode,*values))
            continue
        batch.append((row[0],min(now,stamp),event,problem,version,sdk,mode,theme))
    with closing(events_db()) as c, c:
        c.executemany("INSERT OR IGNORE INTO events VALUES(?,?,?,?,?,?,?,?)",batch)
        if networks and not room(c):networks=[v for v in networks if v[2]!="NET_PROBE"]
        c.executemany("INSERT OR IGNORE INTO networks VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)",networks)

# Streaming relay, fixed destination and sizes, no user-controlled URL,
# forwarded headers, credentials, stored payloads or automatic redirects.
SAMPLE_DOWN=2*1024*1024
SAMPLE_UP=128*1024
SAMPLE_HOST="fra.speedtest.clouvider.net"
# Leave room for a closing download pair during the upload handover.
SAMPLE_SLOTS=threading.BoundedSemaphore(4)

def upload_size(headers,extended):
    lengths=headers.get_all("Content-Length")
    if not lengths or len(lengths)!=1:return None
    raw=lengths[0]
    if len(raw)>7 or not raw.isascii() or not raw.isdecimal():return None
    n=int(raw)
    if str(n)!=raw or n%65536 or not SAMPLE_UP<=n<=4*1024*1024:return None
    return n if extended or n==SAMPLE_UP else None

def sample_allowed(local,remote,auth):
    if local!="10.77.0.1" or not auth or len(auth)!=43:return False
    with closing(sqlite3.connect("devices.sqlite",timeout=.4)) as c:
        row=c.execute("SELECT id FROM devices WHERE auth=? AND disabled=0 AND pub IS NOT NULL",(digest(auth),)).fetchone()
    return bool(row and remote==f"10.77.0.{row[0]}")

def pump(source,count,write,deadline):
    while count:
        if time.monotonic()>=deadline:raise TimeoutError()
        chunk=source.read(min(16384,count))
        if not chunk:raise EOFError()
        if time.monotonic()>=deadline:raise TimeoutError()
        write(chunk)
        count-=len(chunk)

class API(BaseHTTPRequestHandler):
    def log_message(self,*a): pass
    def output(self,data,status=200,typ="application/json"):
        self.send_response(status)
        self.send_header("Content-Type",typ)
        self.send_header("Cache-Control","no-store")
        self.send_header("Content-Length",str(len(data)))
        self.end_headers()
        self.wfile.write(data)
    def sample(self,upload,extended=False):
        self.close_connection=True
        if not sample_allowed(self.connection.getsockname()[0],self.client_address[0],self.headers.get("Authorization")):
            return self.output(b"{}",403)
        size=upload_size(self.headers,extended) if upload else (8*1024*1024 if extended else SAMPLE_DOWN)
        if self.headers.get("Transfer-Encoding") is not None or size is None:
            return self.output(b"{}",400)
        if not SAMPLE_SLOTS.acquire(False):return self.output(b"{}",503)
        try:
            self.connection.settimeout(2)
            deadline=time.monotonic()+(6 if extended else 4.5)
            with closing(http.client.HTTPSConnection(SAMPLE_HOST,timeout=2)) as origin:
                if upload:
                    origin.putrequest("POST","/backend/empty.php")
                    origin.putheader("Content-Type","application/octet-stream")
                    origin.putheader("Content-Length",str(size))
                    origin.endheaders()
                    # Mirror timing and size only. Never relay client data.
                    pump(self.rfile,size,lambda part:origin.send(bytes(len(part))),deadline)
                    with origin.getresponse() as r:
                        if r.status!=200 or r.read(1):raise ValueError()
                    return self.output(b"ok",typ="text/plain")
                origin.request("GET",f"/backend/garbage.php?ckSize={size//1048576}",headers={"Accept-Encoding":"identity"})
                with origin.getresponse() as r:
                    if r.status!=200 or r.headers.get_content_type()!="application/octet-stream":raise ValueError()
                    self.send_response(200)
                    self.send_header("Content-Type","application/octet-stream")
                    self.send_header("Cache-Control","no-store")
                    self.send_header("Content-Length",str(size))
                    self.end_headers()
                    pump(r,size,self.wfile.write,deadline)
        finally:
            SAMPLE_SLOTS.release()
    def do_POST(self):
        if self.path=="/measure/up":return self.sample(True,True)
        if self.path=="/sample/up":return self.sample(True)
        try:
            if self.path=="/traces":
                self.close_connection=True
                sizes=self.headers.get_all("Content-Length",[])
                auth=self.headers.get_all("Authorization",[])
                if (len(sizes)!=1 or len(auth)!=1 or self.headers.get("Transfer-Encoding") is not None
                        or not sizes[0].isascii() or not sizes[0].isdecimal() or not 0<int(sizes[0])<=16384):
                    raise ValueError()
                size=int(sizes[0])
                raw=self.rfile.read(size)
                if len(raw)!=size:raise ValueError()
                if not receive_traces(auth[0],json.loads(raw)):return self.output(b"{}",503)
                return self.output(b"ok",typ="text/plain")
            if self.path=="/events":
                size=int(self.headers["Content-Length"])
                if not 0<size<=4096: raise ValueError()
                receive(self.headers.get("Authorization",""),json.loads(self.rfile.read(size)))
                return self.output(b"ok",typ="text/plain")
            if self.path!="/activate": raise ValueError()
            size=int(self.headers["Content-Length"])
            if not 0<size<1024: raise ValueError()
            a=json.loads(self.rfile.read(size))
            data=activate(a["pub"],a["code"],a["auth"])
            self.output(json.dumps(data).encode())
        except Exception:
            time.sleep(.45)
            self.output(b"{}",403)
    def do_GET(self):
        if self.path=="/measure/down":return self.sample(False,True)
        if self.path=="/sample/down":return self.sample(False)
        if self.path=="/ping": return self.output(b"ok")
        if self.path.startswith("/first/"):
            token=self.path[7:]
            if len(token)==43:
                try:
                    ticket=Path("download-"+digest(token))
                    if time.time()-ticket.stat().st_mtime<86400:
                        ticket.unlink()
                        return self.apk()
                except FileNotFoundError: pass
        auth=digest(self.headers.get("Authorization",""))
        with closing(db()) as c:
            ok=c.execute("SELECT 1 FROM devices WHERE auth=? AND disabled=0 AND pub IS NOT NULL",(auth,)).fetchone()
        if ok and self.path=="/version": return self.output(Path("version").read_bytes())
        if ok and self.path=="/release": return self.apk()
        self.output(b"{}",403)
    def apk(self):
        # A mobile connection can stall for longer than the request timeout.
        # Keep the opened release consistent across an atomic replacement.
        with Path("IceVPN.apk").open("rb") as f:
            size=os.fstat(f.fileno()).st_size
            tag='"'+hashlib.file_digest(f,"sha256").hexdigest()+'"'
            offset=0
            requested=self.headers.get("Range","")
            if requested.startswith("bytes=") and requested.endswith("-") and self.headers.get("If-Range")==tag:
                start=requested[6:-1]
                if start.isascii() and start.isdecimal() and len(start)<=12:
                    offset=int(start)
                    if offset>=size:
                        self.send_response(416)
                        self.send_header("Content-Range",f"bytes */{size}")
                        self.send_header("Content-Length","0")
                        self.end_headers()
                        return
            f.seek(offset)
            self.connection.settimeout(60)
            self.send_response(206 if offset else 200)
            self.send_header("Content-Type","application/vnd.android.package-archive")
            self.send_header("Cache-Control","private, no-store")
            self.send_header("Content-Length",str(size-offset))
            self.send_header("Accept-Ranges","bytes")
            self.send_header("ETag",tag)
            if offset: self.send_header("Content-Range",f"bytes {offset}-{size-1}/{size}")
            self.end_headers()
            deadline=time.monotonic()+600
            while chunk:=f.read(65536):
                if time.monotonic()>deadline: break
                self.wfile.write(chunk)

class Server(ThreadingHTTPServer):
    slots=threading.BoundedSemaphore(16)
    def process_request(self,s,addr):
        if not self.slots.acquire(False): return self.shutdown_request(s)
        try:
            s.settimeout(8)
            super().process_request(s,addr)
        except Exception:
            self.slots.release()
            raise
    def process_request_thread(self,s,addr):
        try:
            with tls.wrap_socket(s,server_side=True) as conn: self.finish_request(conn,addr)
        except Exception: pass
        finally:
            self.shutdown_request(s)
            self.slots.release()

def health_reply(packet):
    # Only for already authenticated WireGuard traffic. A fixed-size response
    # never reflects arbitrary payloads, and cannot be mistaken for a request.
    if len(packet)==20 and packet.startswith(b"NVQ1"):
        return b"NVA1"+packet[4:]
    if len(packet)==28 and packet.startswith(b"NVQ2") and 0<int.from_bytes(packet[4:12],"big")<=LONG_MAX:
        return b"NVA2"+packet[4:]

def health_loop(sock):
    while True:
        try:
            packet,peer=sock.recvfrom(29)
            begin=time.monotonic_ns()
            stamp=time.time_ns()//1000000
            response=health_reply(packet)
            if response is not None:
                replied=False
                try: replied=sock.sendto(response,peer)==len(response)
                finally:
                    send_us=(time.monotonic_ns()-begin)//1000
                    request_id=int.from_bytes(packet[4:12],"big") if len(packet)==28 else 0
                    count_health(peer[0],replied,request_id,stamp,send_us)
        except OSError:
            time.sleep(.05)

def start_health(port):
    # No public UDP mapping. Constrain both the interface and the address.
    sock=socket.socket(socket.AF_INET,socket.SOCK_DGRAM)
    sock.setsockopt(socket.SOL_SOCKET,socket.SO_BINDTODEVICE,b"wg0")
    sock.bind(("10.77.0.1",port))
    threading.Thread(target=health_loop,args=(sock,),daemon=True).start()

def ports(env):
    def number(key):
        value=env.get(key,"")
        if not (value.isascii() and value.isdecimal() and len(value)<=5
                and not value.startswith("0") and 1024<=int(value)<=65535):
            raise ValueError("Missing or invalid port configuration for "+key)
        return int(value)
    wg=number("ICE_WG_PORT")
    api=number("ICE_API_PORT")
    old=number("ICE_PREVIOUS_API_PORT") if env.get("ICE_PREVIOUS_API_PORT") else None
    if len({wg,api,old})!=3:
        raise ValueError("Port configuration overlaps")
    return wg,api,old

if __name__=="__main__":
    import sys
    _,port,previous=ports(os.environ)
    if sys.argv[1:]==["--check-ports"]:
        sys.exit(0)
    setup()
    threading.Thread(target=housekeeping,daemon=True).start()
    tls=ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
    tls.load_cert_chain("cert.pem","tls.key")
    start_health(port)
    primary=Server(("0.0.0.0",port),API)
    if previous:
        # Keep older clients working inside WireGuard only during a rollout.
        legacy=Server(("10.77.0.1",previous),API)
        threading.Thread(target=legacy.serve_forever,daemon=True).start()
    primary.serve_forever()
