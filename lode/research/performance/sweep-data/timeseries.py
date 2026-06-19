import csv, datetime as dt
rows=[]
with open('net-throughput.csv') as f:
    for line in f:
        if line.startswith('ts') or line.startswith('#') or not line.strip(): continue
        ts,rx,tx,db=line.strip().split(','); rows.append((int(ts),int(rx),int(tx),int(db)))
rows.sort()
def ep(s):
    h,m,sec=map(int,s.split(':')); return int(dt.datetime(2026,6,19,h,m,sec,tzinfo=dt.timezone.utc).timestamp())
phases=[("16/50",ep("22:50:27")),("32/100",ep("22:58:18")),("64/200",ep("23:06:39")),
        ("128/400",ep("23:15:02")),("32/100r",ep("23:23:11")),("end",ep("23:31:47"))]
def label(t):
    lab="?"
    for i in range(len(phases)-1):
        if phases[i][1]<=t<phases[i+1][1]: return phases[i][0]
    return lab
MB=1024*1024; t0=rows[0][0]
out=[("elapsed_s","phase","rx_MBps","store_MBps")]
for i in range(1,len(rows)):
    d=rows[i][0]-rows[i-1][0]
    if d<=0: continue
    out.append((rows[i][0]-t0, label(rows[i][0]),
                round((rows[i][1]-rows[i-1][1])/d/MB,1),
                round((rows[i][3]-rows[i-1][3])/d/MB,1)))
with open('throughput-timeseries.csv','w',newline='') as f:
    csv.writer(f).writerows(out)
# burst stats per phase: fraction of samples with rx>20 MB/s, max rx
from collections import defaultdict
samp=defaultdict(list)
for e,p,rx,st in out[1:]: samp[p].append(rx)
print(f"{'phase':9}{'samples':>8}{'%>20MBps':>9}{'%>60MBps':>9}{'maxRX':>7}")
for p in ["16/50","32/100","64/200","128/400","32/100r"]:
    v=samp.get(p,[])
    if not v: continue
    hi=100*sum(1 for x in v if x>20)/len(v); vhi=100*sum(1 for x in v if x>60)/len(v)
    print(f"{p:9}{len(v):>8}{hi:>8.0f}%{vhi:>8.0f}%{max(v):>7.0f}")
print("\nwrote throughput-timeseries.csv ("+str(len(out)-1)+" samples)")
