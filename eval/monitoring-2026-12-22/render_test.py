# The real manifests, re-pointed at a throw-away namespace: no ingress, local test image, anonymous read access for one screenshot.
import re, sys
docs = []
for d in re.split(r"(?m)^---\s*$", sys.stdin.read()):
    if not d.strip() or re.search(r"(?m)^kind: (Ingress|Middleware)$", d):
        continue
    d = d.replace("namespace: rag-chatbot", "namespace: rag-montest").replace("image: rag-chatbot:local", "image: rag-chatbot:montest")
    d = re.sub(r'(name: GF_AUTH_ANONYMOUS_ENABLED\n\s+value: )"false"', r'\1"true"', d)
    docs.append(d.strip("\n"))
print("\n---\n".join(docs))
