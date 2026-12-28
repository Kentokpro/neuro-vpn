"""Offline tests. Never use live device or diagnostic databases."""
import io, os, tempfile, time, unittest
from contextlib import closing
from unittest.mock import patch
import control as api

class Health(unittest.TestCase):
    def test_exact_nonce(self):
        for _ in range(50):
            nonce=os.urandom(16)
            self.assertEqual(api.health_reply(b"NVQ1"+nonce),b"NVA1"+nonce)

    def test_reject_reflection_and_wrong_size(self):
        for packet in (b"",b"NVQ1",b"NVQ1"+bytes(15),b"NVQ1"+bytes(17),
                       b"NVA1"+bytes(16),b"NVQ2"+bytes(16)):
            self.assertIsNone(api.health_reply(packet))

    def test_v2_binary_contract(self):
        for number in (1,258,api.LONG_MAX):
            data=number.to_bytes(8,"big")+os.urandom(16)
            self.assertEqual(api.health_reply(b"NVQ2"+data),b"NVA2"+data)
            for bad in (b"NVQ1"+data,b"NVA2"+data,b"NVQ2"+data[:-1],b"NVQ2"+data+b"x"):
                self.assertIsNone(api.health_reply(bad))
        for bad in (0,2**63,2**64-1):
            self.assertIsNone(api.health_reply(b"NVQ2"+bad.to_bytes(8,"big")+bytes(16)))

class Ports(unittest.TestCase):
    def test_valid(self):
        env=dict(ICE_WG_PORT="1024",ICE_API_PORT="65535")
        self.assertEqual(api.ports(env),(1024,65535,None))
        env["ICE_PREVIOUS_API_PORT"]="1025"
        self.assertEqual(api.ports(env),(1024,65535,1025))

    def test_invalid_or_missing(self):
        for name in ("ICE_WG_PORT","ICE_API_PORT","ICE_PREVIOUS_API_PORT"):
            for value in ("0","1023","65536","-1","1.5","1234/tcp"," 1234","01234","١٢٣٤"):
                env=dict(ICE_WG_PORT="1024",ICE_API_PORT="65535")
                env[name]=value
                self.assertRaises(ValueError,api.ports,env)
        for env in ({},dict(ICE_WG_PORT="1024"),dict(ICE_API_PORT="1025"),
                    dict(ICE_WG_PORT="1024",ICE_API_PORT="1024"),
                    dict(ICE_WG_PORT="1024",ICE_API_PORT="1025",ICE_PREVIOUS_API_PORT="1025")):
            self.assertRaises(ValueError,api.ports,env)

class Events(unittest.TestCase):
    def setUp(self):
        work=tempfile.TemporaryDirectory()
        self.addCleanup(work.cleanup)
        self.addCleanup(os.chdir,os.getcwd())
        os.chdir(work.name)
        api.setup()
        with closing(api.db()) as c, c:
            c.execute("INSERT INTO devices(pub,auth) VALUES(?,?)",("fake",api.digest("client")))
        self.now=int(time.time()*1000)
        self.row=[self.now,"SPLIT_PROBE","TIMEOUT",9,35,1,2]
    def count(self):
        with closing(api.events_db()) as c:
            return c.execute("SELECT count(*) FROM events").fetchone()[0]
    def network(self):
        return [self.now,"NET_FAIL","NONE",17,35,1,2,[2,1,0,1,3,1,8,9,1750,0,1500,2,2,8,4]]

    def test_network_batch(self):
        for mode in range(3):
            batch=[self.row]+[[self.now+mode-3,e,"NONE",17,35,mode,2,self.network()[7]]
                              for e in api.NETWORK_EVENTS]
            for _ in range(2):api.receive("client",dict(events=batch))
        self.assertEqual(self.count(),1)
        with closing(api.events_db()) as c:
            self.assertEqual(c.execute("SELECT COUNT(*) FROM networks").fetchone()[0],3*len(api.NETWORK_EVENTS))
        api.prune(self.now+api.RETENTION)
        with closing(api.events_db()) as c:
            self.assertEqual(c.execute("SELECT count(*) FROM networks").fetchone()[0],0)

    def test_strict_network_fields(self):
        for i,cap in enumerate(api.NET_LIMITS):
            for bad in (-1,cap+1,False,"name",[],None):
                record=self.network()
                record[7][i]=bad
                self.assertRaises(ValueError,api.receive,"client",dict(events=[self.row,record]))
        for i,x in [(1,"APP"),(2,"TIMEOUT"),(3,16),(7,[]),(7,"network")]:
            record=self.network()
            record[i]=x
            self.assertRaises(ValueError,api.receive,"client",dict(events=[record]))
        self.assertRaises(ValueError,api.receive,"client",dict(events=[self.network()[:7]]))
        self.assertRaises(ValueError,api.receive,"wrong",dict(events=[self.network()]))
        self.assertEqual(self.count(),0)

    def test_gateway_rollup(self):
        with patch("control.time.time",return_value=100):
            api.count_health("10.77.0.2",True)
            api.count_health("10.77.0.1",True)
            api.count_health("localhost",True)
            api.flush_health()
            api.count_health("10.77.0.2",False)
            api.flush_health()
        with closing(api.events_db()) as c:
            self.assertEqual(list(c.execute("SELECT * FROM gateway")),[(2,100000,2,1)])
        api.prune(100000+api.RETENTION)
        with closing(api.events_db()) as c:
            self.assertEqual(list(c.execute("SELECT * FROM gateway")),[])

    def trace(self):
        return [self.now,18,1,16,api.LONG_MAX,32,32,86400000,api.LONG_MAX,api.LONG_MAX]

    def rows(self,table):
        with closing(api.events_db()) as c:
            return list(c.execute("SELECT * FROM "+table))

    def test_trace_batch_replay_and_retention(self):
        batch=[self.trace() for _ in range(64)]
        for i,row in enumerate(batch):row[-1]=i
        for _ in range(2):
            self.assertTrue(api.receive_traces("client",dict(rows=batch)))
        self.assertEqual(sorted(self.rows("traces")),[(1,*row) for row in batch])
        api.prune(self.now+api.RETENTION)
        self.assertEqual(self.rows("traces"),[])
        api.receive_traces("client",dict(rows=[[self.now-api.RETENTION,*batch[0][1:]]]))
        self.assertEqual(self.rows("traces"),[])

    def test_trace_auth_and_shape(self):
        good=self.trace()
        for bad in ([],[good]*65,[good[:-1]],[good+[0]],["data"],True):
            self.assertRaises(ValueError,api.receive_traces,"client",dict(rows=bad))
        self.assertRaises(ValueError,api.receive_traces,"client",dict(rows=[good],extra=0))
        for i,cap in enumerate(api.TRACE_LIMITS):
            for bad in (-1,cap+1,False,"text",None,0.0,{}):
                row=self.trace()
                row[i]=bad
                self.assertRaises(ValueError,api.receive_traces,"client",dict(rows=[good,row]))
        for i,v in ((1,17),(3,0)):
            row=self.trace()
            row[i]=v
            self.assertRaises(ValueError,api.receive_traces,"client",dict(rows=[row]))
        self.assertRaises(ValueError,api.receive_traces,"wrong",dict(rows=[good]))
        with closing(api.db()) as c, c:
            c.execute("UPDATE devices SET disabled=1")
        self.assertRaises(ValueError,api.receive_traces,"client",dict(rows=[good]))
        self.assertEqual(self.rows("traces"),[])

    def test_trace_http_envelope(self):
        from email.message import Message
        from unittest.mock import Mock
        raw=api.json.dumps(dict(rows=[self.trace()])).encode()
        def send(sizes,chunked=False):
            req=Mock(path="/traces",rfile=io.BytesIO(raw))
            req.headers=Message()
            req.headers["Authorization"]="client"
            for n in sizes:req.headers["Content-Length"]=str(n)
            if chunked:req.headers["Transfer-Encoding"]="chunked"
            with patch("control.time.sleep"):api.API.do_POST(req)
            return req.output
        for sizes in ([],[0],[len(raw)+1],[16385],[len(raw)]*2):
            send(sizes).assert_called_once_with(b"{}",403)
        send([len(raw)],True).assert_called_once_with(b"{}",403)
        with patch.object(api,"DETAIL_BUDGET",0):
            send([len(raw)]).assert_called_once_with(b"{}",503)
        self.assertEqual(self.rows("traces"),[])
        send([len(raw)]).assert_called_once_with(b"ok",typ="text/plain")
        self.assertEqual(len(self.rows("traces")),1)

    def test_probe_timing_and_send_failure(self):
        from unittest.mock import Mock
        addr=("10.77.0.2",0)
        data=(1234).to_bytes(8,"big")+os.urandom(16)
        sock=Mock()
        sock.recvfrom.side_effect=[(b"NVQ2"+data,addr)]*2
        sock.sendto.side_effect=[28,OSError()]
        with patch("control.time.sleep"),patch("control.time.time_ns",return_value=self.now*1000000), \
             patch("control.time.monotonic_ns",side_effect=[0,12500,30000,35500]):
            self.assertRaises(StopIteration,api.health_loop,sock)
        sock.sendto.assert_called_with(b"NVA2"+data,addr)
        self.assertEqual(self.rows("probes"),[])
        api.flush_health()
        self.assertEqual(sorted(self.rows("probes")),[(2,self.now,1234,5,0),(2,self.now,1234,12,1)])
        self.assertEqual(self.rows("gateway"),[(2,self.now//10000*10000,2,1)])
        api.prune(int(time.time()*1000)+api.RETENTION)
        for t in ("probes","gateway","gateway_stats"):self.assertEqual(self.rows(t),[])

    def test_observer_backpressure(self):
        with patch.object(api,"MAX_PACKETS",1):
            api.count_health("10.77.0.2",True,1,self.now)
            api.count_health("10.77.0.2",True,2,self.now)
        api.flush_health()
        self.assertEqual(len(self.rows("probes")),1)
        self.assertEqual(self.rows("gateway_stats")[0][-1],1)
        self.assertEqual(self.rows("gateway")[0][-2:],(2,2))
        with patch.object(api,"DETAIL_BUDGET",0):
            api.count_health("10.77.0.2",False,3,self.now)
            api.flush_health()
            rec=self.network()
            rec[1]="NET_PROBE"
            api.receive("client",dict(events=[rec,self.network()]))
        self.assertEqual(self.rows("gateway")[0][-2:],(3,2))
        self.assertEqual(len(self.rows("probes")),1)
        self.assertEqual([x[2] for x in self.rows("networks")],["NET_FAIL"])

    def test_counter_deltas(self):
        baseline=(0,12,25,100,30)
        self.assertEqual(api.changes(baseline,(10000,13,28,200,95)),(10000,1,3,350))
        self.assertEqual(api.changes(baseline,(9000,None,1,80,40)),(9000,None,None,None))
        self.assertEqual(api.changes(None,baseline),(0,None,None,None))

    def test_sample_auth_and_binding(self):
        token="a"*43
        with closing(api.db()) as c, c:
            c.execute("UPDATE devices SET auth=?",(api.digest(token),))
        self.assertTrue(api.sample_allowed("10.77.0.1","10.77.0.1",token))
        self.assertFalse(api.sample_allowed("10.77.0.1","10.77.0.2",token))
        self.assertFalse(api.sample_allowed("localhost","10.77.0.1",token))
        self.assertFalse(api.sample_allowed("10.77.0.1","10.77.0.1","b"*43))
        with closing(api.db()) as c, c:
            c.execute("UPDATE devices SET disabled=1")
        self.assertFalse(api.sample_allowed("10.77.0.1","10.77.0.1",token))

    def test_measurement_events(self):
        batch=[[self.now,name,"NONE",15,35,0,2] for name in ("SAMPLE_OK","SAMPLE_SKIP")]
        api.receive("client",dict(events=batch))
        self.assertEqual(self.count(),2)

    def test_measurement_stages(self):
        names="BOOT_RETRY SAMPLE_LINK SAMPLE_DOWN SAMPLE_UP SAMPLE_CHECK SAMPLE_BUDGET PROBE_STALL".split()
        batch=[[self.now,name,"TIMEOUT",16,35,2,2] for name in names]
        api.receive("client",dict(events=batch))
        self.assertEqual(self.count(),len(names))

    def test_fixed_upload_bounds(self):
        from email.message import Message
        for n in range(2,65):
            h=Message()
            h["Content-Length"]=str(n*65536)
            self.assertEqual(api.upload_size(h,True),n*65536)
            self.assertEqual(api.upload_size(h,False),131072 if n==2 else None)
        for value in ("0","131071","0131072","-131072","garbage","4194305","4259840","９"*5):
            h=Message()
            h["Content-Length"]=value
            self.assertIsNone(api.upload_size(h,True))
        h=Message()
        self.assertIsNone(api.upload_size(h,True))
        for _ in range(2):h["Content-Length"]="131072"
        self.assertIsNone(api.upload_size(h,True))

    def test_sample_limits(self):
        out=io.BytesIO()
        api.pump(io.BytesIO(b"abcdefgh"),4,out.write,time.monotonic()+1)
        self.assertEqual(out.getvalue(),b"abcd")
        self.assertRaises(EOFError,api.pump,io.BytesIO(b""),1,out.write,time.monotonic()+1)
        self.assertRaises(TimeoutError,api.pump,io.BytesIO(b"a"),1,out.write,time.monotonic()-1)

    def test_sample_failure_releases_slots(self):
        from unittest.mock import Mock
        req=Mock()
        req.client_address=("10.77.0.2",0)
        req.connection.getsockname.return_value=("10.77.0.1",0)
        req.headers={}
        slots=api.threading.BoundedSemaphore(1)
        with patch.object(api,"sample_allowed",return_value=True),patch.object(api,"SAMPLE_SLOTS",slots),patch.object(api.http.client,"HTTPSConnection",side_effect=TimeoutError()):
            for _ in range(3):
                self.assertRaises(TimeoutError,api.API.sample,req,False)
            self.assertTrue(slots.acquire(False))
            api.API.sample(req,False)
            req.output.assert_called_once_with(b"{}",503)
            slots.release()

    def test_upload_mirrors_only_size(self):
        from unittest.mock import Mock
        req=Mock()
        req.client_address=("10.77.0.2",0)
        req.connection.getsockname.return_value=("10.77.0.1",0)
        req.headers.get.return_value=None
        req.headers.get_all.return_value=[str(api.SAMPLE_UP)]
        req.rfile=io.BytesIO(b"Z"*api.SAMPLE_UP)
        with patch.object(api,"sample_allowed",return_value=True),patch.object(api.http.client,"HTTPSConnection") as https:
            conn=https.return_value
            response=conn.getresponse.return_value.__enter__.return_value
            response.status=200
            response.read.return_value=b""
            api.API.sample(req,True)
            https.assert_called_once_with(api.SAMPLE_HOST,timeout=2)
            self.assertEqual(b"".join(x.args[0] for x in conn.send.call_args_list),bytes(api.SAMPLE_UP))
            self.assertFalse(any("Authorization" in str(x) for x in conn.putheader.call_args_list))

    def test_auth(self):
        self.assertRaises(ValueError,api.receive,"wrong",dict(events=[self.row]))
        with closing(api.db()) as c, c:
            c.execute("UPDATE devices SET disabled=1")
        self.assertRaises(ValueError,api.receive,"client",dict(events=[self.row]))
        self.assertEqual(self.count(),0)
    def test_network_flags_only(self):
        names="PATH_NONE PATH_UNVERIFIED PATH_VALIDATED PATH_UNKNOWN SPEED_BUSY PROBE_RESCUED".split()
        batch=[[self.now,name,"NONE",11,35,1,2] for name in names]
        api.receive("client",dict(events=batch))
        self.assertEqual(self.count(),len(names))
        self.assertRaises(ValueError,api.receive,"client",dict(events=[batch[0]+["network name"]]))
    def test_strict_schema(self):
        for bad in ([],[self.row]*33,[self.row+["raw"]],[[self.now,"secret",*self.row[2:]]],
                    [[*self.row[:2],"message",*self.row[3:]]],[[*self.row[:-1],20]],[[*self.row[:-1],True]]):
            self.assertRaises(ValueError,api.receive,"client",dict(events=bad))
        self.assertRaises(ValueError,api.receive,"client",dict(events=[self.row],extra="text"))
        self.assertEqual(self.count(),0)
    def test_deduplicate_and_expire(self):
        with patch("control.time.time",return_value=self.now/1000):
            for _ in range(2):
                api.receive("client",dict(events=[self.row,[self.now-api.RETENTION,*self.row[1:]]]))
        self.assertEqual(self.count(),1)
        api.prune(self.now+api.RETENTION-1)
        self.assertEqual(self.count(),1)
        api.prune(self.now+api.RETENTION)
        self.assertEqual(self.count(),0)

if __name__=="__main__": unittest.main()
