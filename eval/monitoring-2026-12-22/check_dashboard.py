"""Runs every query of the dashboard through Grafana and prints what came back.  Run from the project root:
   python3 -I eval/monitoring-2026-12-22/check_dashboard.py <grafana-url> [admin-password-from-env GRAFANA_PASSWORD]"""
import base64, json, os, sys, urllib.parse, urllib.request
URL = sys.argv[1].rstrip("/")
HEADERS = {}
if os.environ.get("GRAFANA_PASSWORD"):
    HEADERS["Authorization"] = "Basic " + base64.b64encode(("admin:" + os.environ["GRAFANA_PASSWORD"]).encode()).decode()

def get(path):
    return json.load(urllib.request.urlopen(urllib.request.Request(URL + path, headers=HEADERS), timeout=20))

print("dashboards:", [d["title"] for d in get("/api/search?type=dash-db")])
empty = []
for panel in json.load(open("k8s/monitoring/chatbot.json"))["panels"]:
    out = []
    for target in panel["targets"]:
        result = get("/api/datasources/proxy/uid/prometheus/api/v1/query?" + urllib.parse.urlencode({"query": target["expr"]}))
        values = [float(r["value"][1]) for r in result["data"]["result"]]
        finite = [v for v in values if v == v]
        out.append(f"{len(values)} series" + (f" (max {max(finite):.3g})" if finite else ""))
        if not finite:
            empty.append(panel["title"])
    print(f"  {panel['title']:<52} {'; '.join(out)}")
print("panels with no data:", sorted(set(empty)))
