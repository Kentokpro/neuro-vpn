"""Offline tests. Never use live device or diagnostic databases."""
import os, tempfile, time, unittest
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
