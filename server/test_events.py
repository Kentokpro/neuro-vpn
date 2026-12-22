"""Offline tests. Never use live device or diagnostic databases."""
import os, tempfile, time, unittest
from contextlib import closing
from unittest.mock import patch
import control as api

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
