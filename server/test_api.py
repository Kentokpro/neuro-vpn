"""Run from the private build directory while the staging server is live."""
import os,subprocess,ssl,urllib.request as u,secrets,json,hashlib
from pathlib import Path
api="https://"+os.environ["ICE_HOST"]+":51821/"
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
identifier=ctl("list").splitlines()[-1].split()[0]
token=secrets.token_urlsafe(32)
try:
 body=dict(pub=pub(),auth=token,code=code)
 assert "server" in json.loads(request("activate",body=body))
 assert request("activate",body=dict(body,pub=pub()))==403
 assert request("release",code)==403
 assert request("version",token).strip()==Path("private/state/version").read_bytes().strip()
 assert request("release",token)==Path("private/state/IceVPN.apk").read_bytes()
finally:
 ctl("revoke",identifier)
assert request("release",token)==403
print("Activation, replay, version, APK, revocation OK")
