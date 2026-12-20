# Applies the PRE-REGISTERED rules (eval/analysis/preregistered-rules.json) to an exported signals file and compares them
# with the live (legacy) gate. Nothing here is tuned. Usage: python3 score_holdout.py signals.tsv
import csv, json, sys
R=json.load(open(__file__.rsplit('/',1)[0]+'/preregistered-rules.json'))
rows=list(csv.DictReader(open(sys.argv[1]),delimiter='\t'))
for r in rows:
    r['y']=1 if r['label']=='ANSWER' else 0
    for k in ('topSim','cov','ceExp'): r[k]=float(r[k])
    r['terms']=int(r['terms']); r['missing']=int(r['missing'])
def legacy(r): return r['legacy']=='ANSWER'
def candA(r):
    a=R['candidateA']
    if r['topSim']<a['floor']: return False
    return r['topSim']>=a['strong'] or r['ceExp']>=a['ceAccept'] or (r['cov']>=a['covMin'] and r['ceExp']>=a['ceMin'])
def candB(r):
    b=R['candidateB']
    if r['topSim']<b['floor']: return False
    z=b['b']+sum(w*(r[f]-m)/s for w,f,m,s in zip(b['w'],b['features'],b['mu'],b['sd']))
    return z>b['threshold']
P=[r for r in rows if r['y']]; N=[r for r in rows if not r['y']]
print(f'{len(rows)} cases reaching retrieval: {len(P)} answerable, {len(N)} unanswerable')
res={}
for name,f in (('legacy (live gate)',legacy),('candidate A (rule + cross-encoder)',candA),('candidate B (logistic + cross-encoder)',candB)):
    tp=sum(1 for r in P if f(r)); tn=sum(1 for r in N if not f(r))
    res[name]=(tp,tn)
    print(f'  {name:40s} answered {tp:2d}/{len(P)} of the answerable   declined {tn:2d}/{len(N)} of the unanswerable   correct {tp+tn}/{len(rows)}')
base=sum(res['legacy (live gate)'])
for name,(tp,tn) in res.items():
    if name.startswith('legacy'): continue
    ok=(tp+tn-base>=4) and (tn>=res['legacy (live gate)'][1])
    print(f'  adopt {name.split(" (")[0]}?  {"YES" if ok else "NO"}  ({tp+tn-base:+d} cases vs legacy; specificity {"not lower" if tn>=res["legacy (live gate)"][1] else "LOWER"})')
