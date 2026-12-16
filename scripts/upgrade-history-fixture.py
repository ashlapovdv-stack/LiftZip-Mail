"""Seed or check synthetic mail in a stopped emulator's copy of the shipped database."""
import json
import sqlite3
import sys
import xml.etree.ElementTree as ET
from contextlib import closing
from pathlib import Path


ACCOUNT = "upgrade-history"
SAVED = f"{ACCOUNT}:23:17"
PENDING = f"{ACCOUNT}:23:18"
BODY = "old"
LEGACY_TOKENS = "g57k g59r gl6vf gejrz ghcfk gbpk4"
HEADER = {
    "id": SAVED, "account": ACCOUNT, "uid": 17, "validity": 23, "remoteFolder": "INBOX",
    "sender": "", "email": "", "to": "", "subject": "", "body": BODY, "date": 101,
    "unread": True, "starred": True, "folder": "inbox", "contentCached": False, "searchOnly": True,
}
JOB = {"id": "legacy-job", "accounts": [ACCOUNT], "status": "paused"}


def seed(db, prefs):
    address = "ci@example.invalid"
    account = {
        "id": ACCOUNT, "name": "Upgrade fixture", "email": address, "username": address,
        "provider": "CUSTOM", "imapHost": "imap.example.invalid", "imapPort": 993,
        "imapStartTls": False, "smtpHost": "smtp.example.invalid", "smtpPort": 465,
        "smtpStartTls": False, "secret": "", "enabled": False, "colorSlot": 0,
    }
    with db:
        db.execute("INSERT INTO accounts VALUES (?, ?)", (ACCOUNT, json.dumps(account)))
        draft = dict(HEADER, id="prior-draft", uid=0, validity=0, folder="drafts",
                     subject="Unfinished", body="Keep this draft", searchOnly=False,
                     contentCached=True, unread=False, starred=False)
        db.execute("INSERT INTO messages(id,account_id,folder,data,message_date) VALUES (?,?,?,?,?)",
                   (draft["id"], ACCOUNT, "drafts", json.dumps(draft), 101))
        db.execute("INSERT INTO archive_accounts VALUES (?, 101)", (ACCOUNT,))
        db.execute("INSERT INTO archive_folders(account_id,path,role,validity,checked,served) "
                   "VALUES (?, 'INBOX', 'INBOX', 23, 101, 101)", (ACCOUNT,))
        saved = db.execute("INSERT INTO archive_entries(account_id,path,uid,message_id,unread,starred,header,date) "
                           "VALUES (?, 'INBOX', 17, ?, 1, 1, ?, 101)",
                           (ACCOUNT, SAVED, json.dumps(HEADER))).lastrowid
        db.execute("INSERT INTO archive_entries(account_id,path,uid,message_id,unread,starred) "
                   "VALUES (?, 'INBOX', 18, ?, 0, 0)", (ACCOUNT, PENDING))
        # The .65 index stores base-36 UTF-16 trigram hashes for the normalized search fields.
        db.execute("INSERT INTO archive_text(docid, grams, searchable, body) VALUES (?, ?, ?, ?)",
                   (saved, LEGACY_TOKENS, "   old   ", BODY))
        if "bytes" in {row[1] for row in db.execute("PRAGMA table_info(archive_entries)")}:
            # Future baseline APKs already use the migrated schema.
            db.execute("UPDATE archive_entries SET bytes=? WHERE docid=?",
                       (len(json.dumps(HEADER).encode()) + len(BODY.encode()), saved))
    assert db.execute("PRAGMA wal_checkpoint(TRUNCATE)").fetchone()[0] == 0
    for key in ("history-download", "search-archive-mobile", "mail-style", "history-mode-v2", "history-accounts-v2"):
        existing = prefs.find(f"./*[@name='{key}']")
        if existing is not None:
            prefs.remove(existing)
    ET.SubElement(prefs, "string", name="history-download").text = json.dumps(JOB)
    ET.SubElement(prefs, "boolean", name="search-archive-mobile", value="true")
    ET.SubElement(prefs, "string", name="mail-style").text = "frost"


def verify(db, prefs):
    assert prefs.findtext("string[@name='history-mode-v2']") == "paused", "Pause was lost"
    selection = prefs.findall("set[@name='history-accounts-v2']/string")
    assert [item.text for item in selection] == [ACCOUNT], "Selected account changed"
    assert prefs.find("boolean[@name='search-archive-mobile']").get("value") == "true"
    assert prefs.findtext("string[@name='mail-style']") == "frost"
    account = json.loads(db.execute("SELECT data FROM accounts WHERE id=?", (ACCOUNT,)).fetchone()[0])
    assert account["enabled"] is False and account["email"] == "ci@example.invalid"
    draft = json.loads(db.execute("SELECT data FROM messages WHERE id='prior-draft' AND account_id=? "
                                  "AND folder='drafts'", (ACCOUNT,)).fetchone()[0])
    assert draft["body"] == "Keep this draft" and draft["subject"] == "Unfinished"
    rows = db.execute("""
        SELECT e.message_id, e.uid, e.unread, e.starred, e.header, t.body, e.bytes
        FROM archive_entries e LEFT JOIN archive_text t ON t.docid=e.docid
        JOIN archive_folders f USING(account_id,path)
        WHERE f.account_id=? AND f.path='INBOX' AND f.validity=23 ORDER BY e.uid
    """, (ACCOUNT,)).fetchall()
    assert len(rows) == 2, "Unexpected inventory after upgrade"
    saved, pending = rows
    assert saved[:4] == (SAVED, 17, 1, 1) and json.loads(saved[4]) == HEADER
    assert saved[5] == BODY and saved[6] > 0, "Archived body missing from migrated storage"
    assert pending == (PENDING, 18, 0, 0, None, None, 0), "Pending UID or its flags changed"


if __name__ == "__main__":
    mode, folder = sys.argv[1:]
    prefs_file = Path(folder) / "mail-settings.xml"
    prefs = ET.parse(prefs_file)
    with closing(sqlite3.connect(Path(folder) / "mail-v1.db")) as db:
        db.execute("PRAGMA foreign_keys=ON")
        if mode == "seed":
            seed(db, prefs.getroot())
            prefs.write(prefs_file, encoding="utf-8", xml_declaration=True)
        elif mode == "verify":
            verify(db, prefs.getroot())
        else:
            raise ValueError(mode)
