import os, struct, sys, tempfile
os.environ["TANDEM_DATA"] = tempfile.mkdtemp()
sys.path.insert(0, os.path.join(os.path.dirname(__file__), ".."))
from tandem import ancs, maps

# Notification Source
ev = ancs.parse_source(bytes([0, 0x18 | 0x04, 4, 1]) + struct.pack("<I", 77))
assert ev == {"event": "added", "uid": 77, "category": "social", "silent": False, "important": False,
              "preexisting": True, "positive": True, "negative": True}, ev

# Request encoding
req = ancs.get_notification_attributes(77)
assert req[:5] == b"\x00" + struct.pack("<I", 77) and req[5] == 0 and req[6:9] == b"\x01\x80\x00", req.hex()

# Data source response split over 3 packets
def attr(i, v): b = v.encode(); return bytes([i]) + struct.pack("<H", len(b)) + b
resp = b"\x00" + struct.pack("<I", 77) + attr(0, "net.whatsapp.WhatsApp") + attr(1, "Mum") + attr(2, "") + \
    attr(3, "Dinner at 7? 🍝") + attr(5, "20261211T083500") + attr(6, "Reply") + attr(7, "Clear")
app = b"\x01net.whatsapp.WhatsApp\x00" + attr(0, "WhatsApp")
a = ancs.DataAssembler()
out = a.feed(resp[:10]) + a.feed(resp[10:30]) + a.feed(resp[30:] + app[:5]) + a.feed(app[5:])
assert len(out) == 2, out
assert out[0]["attrs"][1] == "Mum" and out[0]["attrs"][3] == "Dinner at 7? 🍝" and out[0]["attrs"][7] == "Clear"
assert out[1] == {"kind": "app", "app": "net.whatsapp.WhatsApp", "name": "WhatsApp"}
assert ancs.parse_date("20261211T083500")
assert ancs.perform_action(77, False) == b"\x02" + struct.pack("<I", 77) + b"\x01"

# bMessage round trip
raw = maps.build_bmessage("+447700900123", "Hi\nthere").decode()
assert "LENGTH:" in raw and "TEL:+447700900123" in raw
ln = int(raw.split("LENGTH:")[1].split("\r\n")[0])
body = raw.split("LENGTH:")[1].split("\r\n", 1)[1]
assert body.encode()[:ln].endswith(b"END:MSG\r\n"), body
incoming = ("BEGIN:BMSG\r\nVERSION:1.0\r\nSTATUS:UNREAD\r\nTYPE:SMS_GSM\r\nFOLDER:TELECOM/MSG/INBOX\r\n"
            "BEGIN:VCARD\r\nVERSION:2.1\r\nN:Smith;Jo\r\nTEL:+447700900456\r\nEND:VCARD\r\n"
            "BEGIN:BENV\r\nBEGIN:VCARD\r\nVERSION:2.1\r\nTEL:+447700900123\r\nEND:VCARD\r\n"
            "BEGIN:BBODY\r\nCHARSET:UTF-8\r\nLENGTH:30\r\nBEGIN:MSG\r\nRunning late\r\nsorry\r\nEND:MSG\r\nEND:BBODY\r\nEND:BENV\r\nEND:BMSG\r\n")
p = maps.parse_bmessage(incoming)
assert p == {"text": "Running late\nsorry", "name": "Jo Smith", "number": "+447700900456"}, p
assert maps.parse_timestamp("20261211T083500") > 0
print("all parser tests passed")
