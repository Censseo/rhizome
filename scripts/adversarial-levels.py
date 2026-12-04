# Usage: python3 scripts/adversarial-levels.py <repo-root> [--list]
# Reads docs/adversarial/spec.md with the same row regex as AdversarialProtocolTest and
# prints verdict counts and proof-level counts. A scenario sits at the highest level of its proofs.
import re, sys, os, collections
root = sys.argv[1]
doc = open(os.path.join(root, 'docs/adversarial/spec.md'), encoding='utf-8').read()
ID = r"[A-Z][A-Z0-9]{1,6}-\d{2}"
ROW = re.compile(r"^\|\s*(" + ID + r")\s*\|(.+)\|\s*$", re.M)
PREF = re.compile(r"`([a-z0-9\-]+/src/[^`#]+\.java)#(\w+)`")
def strip(src):
    src = re.sub(r"(?s)/\*.*?\*/", " ", src)
    return re.sub(r"//[^\n]*", " ", src)
NET = re.compile(r"new RhizomeNode\(|RhizomeNode\.(assemble|builder|start)|ProcessHarness|TestNetwork|SnapTestFixture|NodeAssembly|\.start\(\)\s*;\s*$", re.M)
SURF = re.compile(r"ServerSocket|new Socket\(|HttpServer|NodeApi|ExplorerApi|ContractApi|BoxApi|TokenApi|RoutingServlet|HttpClient|ActiveJ|Eventloop|SnapshotService|http://localhost|127\.0\.0\.1")
def classify(relpath, method):
    p = os.path.join(root, relpath)
    if not os.path.exists(p):
        return 'missing'
    if '/e2e/' in relpath:
        return 'network'
    src = strip(open(p, encoding='utf-8').read())
    m = re.search(r"void\s+" + re.escape(method) + r"\s*\(", src)
    if not m:
        return 'missing'
    nxt = re.search(r"@Test\b", src[m.end():])
    body = src[m.start(): m.end() + (nxt.start() if nxt else len(src))]
    if NET.search(body):
        return 'network'
    if SURF.search(body):
        return 'surface'
    return 'component'
ORDER = {'none': 0, 'component': 1, 'surface': 2, 'network': 3}
verdicts = collections.Counter(); levels = collections.Counter(); out = []
for m in ROW.finditer(doc):
    cols = m.group(2).split('|')
    if len(cols) < 4: continue
    rid, verdict, proof = m.group(1), cols[2].strip(), cols[3].strip()
    verdicts[verdict] += 1
    refs = PREF.findall(proof)
    best, detail = 'none', []
    for f, meth in refs:
        l = classify(f, meth)
        detail.append((f.rsplit('/',1)[-1], meth, l))
        if ORDER.get(l, 0) > ORDER[best]: best = l
    levels[best] += 1
    out.append((rid, verdict, best, detail))
print("scenarios", sum(verdicts.values()), "verdicts", dict(verdicts))
print("levels", {k: levels[k] for k in ['component','surface','network','none']})
if '--list' in sys.argv:
    for rid, v, b, d in out:
        print(rid, v, b, [x for x in d if x[2] == 'missing'])
