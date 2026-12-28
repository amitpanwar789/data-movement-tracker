"""Reference implementation of HLD section 4.4. Regenerates pii-test-cases.json."""
import hashlib, hmac, json, pathlib, random, re

D = [[0,1,2,3,4,5,6,7,8,9],[1,2,3,4,0,6,7,8,9,5],[2,3,4,0,1,7,8,9,5,6],[3,4,0,1,2,8,9,5,6,7],[4,0,1,2,3,9,5,6,7,8],
     [5,9,8,7,6,0,4,3,2,1],[6,5,9,8,7,1,0,4,3,2],[7,6,5,9,8,2,1,0,4,3],[8,7,6,5,9,3,2,1,0,4],[9,8,7,6,5,4,3,2,1,0]]
P = [[0,1,2,3,4,5,6,7,8,9],[1,5,7,6,2,8,3,0,9,4],[5,8,0,3,7,9,6,1,4,2],[8,9,1,6,0,4,3,5,2,7],
     [9,4,5,3,1,2,6,8,7,0],[4,2,8,6,5,7,3,9,0,1],[2,7,9,3,8,0,6,4,1,5],[7,0,4,6,9,1,3,2,5,8]]

def verhoeff(s):
    c = 0
    for i, x in enumerate(reversed(s)): c = D[c][P[i % 8][int(x)]]
    return c == 0

def luhn(s):
    return sum(int(x) if i % 2 == 0 else sum(divmod(int(x) * 2, 10)) for i, x in enumerate(reversed(s))) % 10 == 0

digits = lambda s: re.sub(r"[ -]", "", s)
DETECTORS = [
    ("CARD", r"\b(?:\d{13,19}|\d{4}[ -]\d{4}[ -]\d{4}[ -]\d{4}|\d{4}[ -]\d{6}[ -]\d{5})\b", digits, luhn),
    ("AADHAAR", r"\b[2-9]\d{3}[ -]?\d{4}[ -]?\d{4}\b", digits, verhoeff),
    ("IN_PAN", r"\b[A-Za-z]{3}[ABCFGHJLPTabcfghjlpt][A-Za-z]\d{4}[A-Za-z]\b", str.upper, lambda s: True),
]

def scan(text):
    found = {}
    for name, rx, norm, ok in DETECTORS:
        out, pos = "", 0
        while m := re.compile(rx, re.ASCII).search(text, pos):
            v = norm(m.group())
            if ok(v):
                found.setdefault(name, set()).add(v)
                out += text[pos:m.start()] + f"[{name}]"
                pos = m.end()
            else:
                # Skip only the first group: in "2024 9999 9999 0019" the real number overlaps the failed match.
                end = m.start() + len(re.split("[ -]", m.group())[0])
                out += text[pos:end]
                pos = end
        text = out + text[pos:]
    return {k: sorted(v) for k, v in found.items()}, text

def make_aadhaar(r):
    base = str(r.randint(2, 9)) + "".join(str(r.randint(0, 9)) for _ in range(10))
    return next(base + str(i) for i in range(10) if verhoeff(base + str(i)))

def make_card(r):
    base = "4" + "".join(str(r.randint(0, 9)) for _ in range(14))
    return next(base + str(i) for i in range(10) if luhn(base + str(i)))

def make_pan(r):
    L = "ABCDEFGHIJKLMNOPQRSTUVWXYZ"
    return "".join(r.choices(L, k=3)) + r.choice("ABCFGHJLPT") + r.choice(L) + f"{r.randint(0, 9999):04d}" + r.choice(L)

NAMED = {
    "empty": "", "no pii": "Total 12345 for order AB12, call 9876543210",
    "valid pan": "PAN is ABCPE1234F.", "lowercase pan": "abcpe1234f", "invalid fourth letter": "ABCDE1234F",
    "pan inside a word": "XABCPE1234F ABCPE1234FX", "duplicate pan counted once": "ABCPE1234F, abcpe1234f",
    "valid aadhaar": "999999990019", "aadhaar with spaces": "9999 9999 0019", "aadhaar with hyphens": "9999-9999-0019",
    "bad verhoeff": "999999990010", "aadhaar cannot start with 1": "199999990019",
    "valid card": "4111111111111111", "card with spaces": "4111 1111 1111 1111", "card with hyphens": "4111-1111-1111-1111",
    "card then cvv": "4111 1111 1111 1111 123", "amex": "3782 822463 10005", "bad luhn": "4111111111111112",
    "aadhaar after a year": "year 2024 9999 9999 0019", "card after four digits": "1234 4111 1111 1111 1111",
    "aadhaar list after a year": "2024 9999 9999 0019 9999 9999 0019",
    "all types in csv": "id,pan,aadhaar,card\n1,ABCPE1234F,999999990019,4111111111111111\n",
    "json text": '{"pan":"ABCPE1234F","n":1}', "non-ascii text": "ग्राहक ABCPE1234F naïve €5",
    "unicode lookalikes do not match": "ABCPE1234\u017f ABCPE1234\u212a \u0967\u0967\u0967\u0967",
    "underscore joins words": "x_ABCPE1234F",
}

if __name__ == "__main__":
    r = random.Random(7)
    texts = dict(NAMED)
    for i in range(60):
        parts = [r.choice([make_pan, make_aadhaar, make_card, lambda r: str(r.randint(0, 10**r.randint(1, 20))), lambda r: r.choice(["hello", "x", "₹"])])(r) for _ in range(r.randint(1, 12))]
        parts = [" ".join(p[j:j+4] for j in range(0, len(p), 4)) if p.isdigit() and r.random() < .4 else p for p in parts]
        texts[f"random {i}"] = r.choice([" ", ",", "\n", "-", "_"]).join(parts)
    cases = []
    for name, text in texts.items():
        found, redacted = scan(text)
        cases.append({"name": name, "text": text, "values": found, "redacted": redacted})
    fp = [{"data_type": t, "value": v, "fingerprint": hmac.new(b"poc-test-key", f"{t}:{v}".encode(), hashlib.sha256).hexdigest()}
          for t, v in [("IN_PAN", "ABCPE1234F"), ("AADHAAR", "999999990019"), ("CARD", "4111111111111111")]]
    out = {"note": "All values are generated. 'values' maps data type to sorted distinct normalised values.", "fingerprint_key": "poc-test-key", "fingerprints": fp, "cases": cases}
    pathlib.Path(__file__).with_name("pii-test-cases.json").write_text(json.dumps(out, indent=1, ensure_ascii=False) + "\n", encoding="utf-8")
