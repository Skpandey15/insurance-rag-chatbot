# Offline analysis of the relevance signals exported by GET /v1/admin/eval/signals.tsv (stdlib only, no numpy).
# Usage: curl -s http://127.0.0.1:8765/v1/admin/eval/signals.tsv > signals.tsv; python3 eval/analysis/analyze.py
# Reports leave-one-out cross-validated AUC and recall-at-specificity for feature sets, against the legacy gate.

import csv, math, itertools, sys
rows=list(csv.DictReader(open('signals.tsv'),delimiter='\t'))
for r in rows:
    for k in ('topSim','cov','sentMax','sentMaxExp','winMax','ctxMax','headMax','corpusMax','corpusMean','corpusStd','rrfTop'): r[k]=float(r[k])
    r['terms']=int(r['terms']); r['missing']=int(r['missing'])
    r['z']=(r['sentMax']-r['corpusMean'])/r['corpusStd']
    r['y']=1 if r['label']=='ANSWER' else 0
    r['legacyOK']=1 if r['legacy']=='ANSWER' else 0
    r['missFrac']=r['missing']/max(1,r['terms'])
pos=[r for r in rows if r['y']]; neg=[r for r in rows if not r['y']]
def stats(pred):
    tp=sum(1 for r in pos if pred(r)); tn=sum(1 for r in neg if not pred(r))
    return tp/len(pos), tn/len(neg)
rec,spec=stats(lambda r:r['legacyOK'])
print(f'LEGACY gate on tuning data: recall {rec:.2f} ({int(rec*len(pos))}/{len(pos)})  specificity {spec:.2f} ({int(spec*len(neg))}/{len(neg)})  balanced {(rec+spec)/2:.3f}')

# --- tiny logistic regression (stdlib only), standardized features, L2
def fit(train, feats, l2=0.05, iters=800, lr=0.3):
    mu=[sum(r[f] for r in train)/len(train) for f in feats]
    sd=[(sum((r[f]-m)**2 for r in train)/len(train))**.5 or 1 for f,m in zip(feats,mu)]
    w=[0.0]*len(feats); b=0.0
    # class-balanced weights so the minority class (decline) counts equally
    npos=sum(r['y'] for r in train); nneg=len(train)-npos
    wp=len(train)/(2*npos); wn=len(train)/(2*nneg)
    X=[[(r[f]-m)/s for f,m,s in zip(feats,mu,sd)] for r in train]
    for _ in range(iters):
        gw=[0.0]*len(feats); gb=0.0
        for x,r in zip(X,train):
            z=b+sum(wi*xi for wi,xi in zip(w,x)); p=1/(1+math.exp(-max(-30,min(30,z))))
            wt=wp if r['y'] else wn
            e=(p-r['y'])*wt
            for i,xi in enumerate(x): gw[i]+=e*xi
            gb+=e
        w=[wi-lr*(g/len(train)+l2*wi) for wi,g in zip(w,gw)]; b-=lr*gb/len(train)
    return mu,sd,w,b
def score(model, r, feats):
    mu,sd,w,b=model
    return b+sum(wi*(r[f]-m)/s for wi,f,m,s in zip(w,feats,mu,sd))
def loocv(feats, **kw):
    sc=[]
    for i,r in enumerate(rows):
        m=fit(rows[:i]+rows[i+1:],feats,**kw); sc.append((score(m,r,feats),r['y']))
    return sc
def auc_of(sc):
    P=[s for s,y in sc if y]; N=[s for s,y in sc if not y]
    return sum((p>n)+.5*(p==n) for p in P for n in N)/(len(P)*len(N))
def at_spec(sc, target_spec):
    # best recall subject to specificity >= target: choose threshold from negatives' scores
    N=sorted(s for s,y in sc if not y); P=[s for s,y in sc if y]
    k=math.ceil(target_spec*len(N))   # number of negatives that must be rejected
    thr=N[k-1] if k>0 else -1e9       # reject all negatives with score <= thr
    return sum(1 for p in P if p>thr)/len(P)
base=['topSim','cov']
sets={'topSim+cov (legacy features)':base,
 '+sentMaxExp':base+['sentMaxExp'],
 '+ctxMax':base+['ctxMax'],
 '+z':base+['z'],
 '+sentMaxExp+ctxMax':base+['sentMaxExp','ctxMax'],
 '+sentMaxExp+z+headMax':base+['sentMaxExp','z','headMax'],
 '+missing,terms':base+['missing','terms'],
 '+sentMaxExp+missFrac':base+['sentMaxExp','missFrac'],
 'all':['topSim','cov','sentMaxExp','ctxMax','z','headMax','winMax','corpusMax','missing','terms','rrfTop'],
}
print('\nleave-one-out cross-validated results (each case scored by a model that never saw it):')
print(f'{"features":34s} {"AUC":>5s}  recall@spec(legacy={spec:.2f})  recall@spec0.90  recall@spec0.95')
for name,fs in sets.items():
    sc=loocv(fs); print(f'{name:34s} {auc_of(sc):5.3f}  {at_spec(sc,spec):>18.2f}  {at_spec(sc,.90):>14.2f}  {at_spec(sc,.95):>14.2f}')
