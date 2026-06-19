import csv, datetime as dt
rows=[]
with open('net-throughput.csv') as f:
    for line in f:
        if line.startswith('ts') or line.startswith('#') or not line.strip(): continue
        ts,rx,tx,db=line.strip().split(',')
        rows.append((int(ts),int(rx),int(tx),int(db)))
rows.sort()
def ep(s):  # "HH:MM:SS" UTC on 2026-06-19 -> epoch
    h,m,sec=map(int,s.split(':'))
    return int(dt.datetime(2026,6,19,h,m,sec,tzinfo=dt.timezone.utc).timestamp())
phases=[("16/50",ep("22:50:27"),ep("22:58:18")),
        ("32/100",ep("22:58:18"),ep("23:06:39")),
        ("64/200",ep("23:06:39"),ep("23:15:02")),
        ("128/400",ep("23:15:02"),ep("23:23:11")),
        ("32/100*",ep("23:23:11"),ep("23:31:47"))]
print(f"{'phase':9} {'cover':>6} {'activeS':>7} {'rx_mean':>8} {'rx_peak':>8} {'store_mean':>10}  (MB/s)")
MB=1024*1024
for name,a,b in phases:
    seg=[r for r in rows if a<=r[0]<b]
    if len(seg)<3:
        print(f"{name:9} {'none':>6}  (netmon not yet running)"); continue
    # active = consecutive samples where db grows (real fetching), to exclude scan/discovery dead time
    rxrate=[]; dbrate=[]; active=0
    for i in range(1,len(seg)):
        d=seg[i][0]-seg[i-1][0]
        if d<=0: continue
        drx=(seg[i][1]-seg[i-1][1])/d/MB
        ddb=(seg[i][3]-seg[i-1][3])/d/MB
        rxrate.append(drx); dbrate.append(ddb)
        if ddb>1: active+=d
    # peak = max over a ~30s sliding window of rx
    peak=0
    for i in range(len(seg)):
        j=i
        while j<len(seg) and seg[j][0]-seg[i][0]<30: j+=1
        if j>i and seg[j-1][0]>seg[i][0]:
            peak=max(peak,(seg[j-1][1]-seg[i][1])/(seg[j-1][0]-seg[i][0])/MB)
    # means over the ACTIVE (db-growing) samples only
    act_rx=[rxrate[k] for k in range(len(dbrate)) if dbrate[k]>1]
    act_db=[dbrate[k] for k in range(len(dbrate)) if dbrate[k]>1]
    rxm=sum(act_rx)/len(act_rx) if act_rx else 0
    dbm=sum(act_db)/len(act_db) if act_db else 0
    cov=f"{seg[0][0]-a}->{seg[-1][0]-a}s"
    print(f"{name:9} {len(seg):>6} {active:>7} {rxm:>8.1f} {peak:>8.1f} {dbm:>10.1f}")
