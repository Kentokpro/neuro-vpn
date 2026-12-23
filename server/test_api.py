"""Run from the private build directory while the staging server is live."""
import os,subprocess,ssl,urllib.request as u,secrets,json,hashlib
from pathlib import Path
api="https://"+os.environ["ICE_HOST"]+":"+os.environ["ICE_API_PORT"]+"/"
context=ssl.create_default_context(cafile="private/state/cert.pem")
def ctl(*args):
 return subprocess.check_output(["docker","exec","icevpn-ice-1","python3","/opt/ice/issue.py",*args]).decode().strip()
def request(path,token="",body=None):
 r=u.Request(api+path,data=json.dumps(body).encode() if body else None,headers={"Authorization":token})
 try:
  with u.urlopen(r,context=context,timeout=10) as resp:return resp.read()
 except u.HTTPError as e:return e.code
def pub():
 return subprocess.check_output(["docker","exec","icevpn-ice-1","sh","-c","wg genkey | wg pubkey"]).decode().strip()
code=ctl("create")
import sqlite3
with sqlite3.connect("file:private/state/devices.sqlite?mode=ro",uri=True) as db:
 identifier=str(db.execute("select id from devices where code=?",(hashlib.sha256(code.encode()).hexdigest(),)).fetchone()[0])
token=secrets.token_urlsafe(32)
try:
 body=dict(pub=pub(),auth=token,code=code)
 assert "server" in json.loads(request("activate",body=body))
 assert request("activate",body=dict(body,pub=pub()))==403
 assert request("release",code)==403
 assert request("version",token).strip()==Path("private/state/version").read_bytes().strip()
 apk=Path("private/state/IceVPN.apk").read_bytes()
 assert request("release",token)==apk
 def partial(start,tag):
  r=u.Request(api+"release",headers={"Authorization":token,"Range":f"bytes={start}-","If-Range":tag})
  return u.urlopen(r,context=context,timeout=30)
 tag='"'+hashlib.sha256(apk).hexdigest()+'"'
 with partial(65536,tag) as response:
  assert response.status==206 and response.headers["ETag"]==tag
  assert response.headers["Content-Range"]==f"bytes 65536-{len(apk)-1}/{len(apk)}"
  assert response.read()==apk[65536:]
 with partial(65536,'"old"') as response:
  assert response.status==200 and response.read()==apk
 try:
  with partial(len(apk),tag): raise AssertionError("Invalid range accepted")
 except u.HTTPError as error: assert error.code==416
finally:
 ctl("revoke",identifier)
assert request("release",token)==403
print("Activation, replay, version, APK, range resume, stale and invalid ranges, revocation OK")
