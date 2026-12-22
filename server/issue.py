from control import *
import sys
action=sys.argv[1]
with closing(db()) as c, c:
    if action=="create":
        code=secrets.token_urlsafe(32)
        row=c.execute("INSERT INTO devices(code) VALUES(?)",(digest(code),))
        if row.lastrowid>254: raise ValueError("address pool exhausted")
        print(code)
    elif action=="list":
        for row in c.execute("SELECT id,pub IS NOT NULL,disabled FROM devices"):print(*row)
    elif action=="revoke":
        c.execute("BEGIN IMMEDIATE")
        n=int(sys.argv[2])
        k=c.execute("SELECT pub FROM devices WHERE id=?",(n,)).fetchone()[0]
        if k: subprocess.run(["wg","set","wg0","peer",k,"remove"],check=True)
        c.execute("UPDATE devices SET disabled=1 WHERE id=?",(n,))
    elif action=="download":
        code=secrets.token_urlsafe(32)
        Path("download-"+digest(code)).touch()
        print(code)
