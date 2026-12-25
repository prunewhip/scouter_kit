#!/usr/bin/env python3
"""A Listen database as Vox 1.53 left it (version 4), filled with the talks of memory_talks.txt, for tools/tour.sh: the app
brings it to the newest version, writes the talks up with the answers given there and shows them on its Memory page.
Usage: memory_db.py TALKS OUTDIR [ZONE, as +0000]   writes OUTDIR/listen.db and OUTDIR/memory_answers.txt
       memory_db.py check DB BEFORE                 what the app has made of it; exits 1 when something is missing, or a
                                                    line is not as it was in BEFORE
The last talk is moved to yesterday, each one before it two days further back. The talk "kitchen" is stored a conversation a
line, as Vox 0.73 to 1.33 did."""
import datetime
import os
import sqlite3
import sys

SCHEMA = """
CREATE TABLE conversations(id INTEGER PRIMARY KEY, started INTEGER NOT NULL, ended INTEGER NOT NULL, title TEXT NOT NULL DEFAULT '',
  meeting INTEGER NOT NULL DEFAULT 0);
CREATE TABLE lines(id INTEGER PRIMARY KEY, conv INTEGER NOT NULL, start INTEGER NOT NULL, end INTEGER NOT NULL, text TEXT NOT NULL,
  words TEXT NOT NULL DEFAULT '', person TEXT NOT NULL DEFAULT '', voice TEXT NOT NULL DEFAULT '', quiet INTEGER NOT NULL DEFAULT 0,
  stage INTEGER NOT NULL DEFAULT 0, emotion TEXT NOT NULL DEFAULT '', sound TEXT NOT NULL DEFAULT '', print BLOB);
CREATE INDEX lines_start ON lines(start);
CREATE INDEX lines_conv ON lines(conv);
CREATE VIRTUAL TABLE lines_fts USING fts4(text, tokenize=porter);
CREATE TABLE people(id TEXT PRIMARY KEY, name TEXT NOT NULL, soft INTEGER NOT NULL DEFAULT 0, centroid BLOB, patterns BLOB,
  created INTEGER NOT NULL);
CREATE TABLE samples(id INTEGER PRIMARY KEY, person TEXT NOT NULL, print BLOB NOT NULL, source TEXT NOT NULL, created INTEGER NOT NULL);
CREATE TABLE negatives(id INTEGER PRIMARY KEY, person TEXT NOT NULL, print BLOB NOT NULL, created INTEGER NOT NULL);
CREATE TABLE voices(id TEXT PRIMARY KEY, label TEXT NOT NULL, centroid BLOB NOT NULL, count INTEGER NOT NULL, updated INTEGER NOT NULL);
ALTER TABLE lines ADD COLUMN model TEXT NOT NULL DEFAULT '';
ALTER TABLE samples ADD COLUMN model TEXT NOT NULL DEFAULT '';
ALTER TABLE negatives ADD COLUMN model TEXT NOT NULL DEFAULT '';
ALTER TABLE voices ADD COLUMN model TEXT NOT NULL DEFAULT '';
ALTER TABLE lines ADD COLUMN vec BLOB;
ALTER TABLE lines ADD COLUMN loud REAL NOT NULL DEFAULT 0;
ALTER TABLE lines ADD COLUMN rate REAL NOT NULL DEFAULT 0;
CREATE TABLE meetings(id INTEGER PRIMARY KEY, title TEXT NOT NULL, started INTEGER NOT NULL, ended INTEGER NOT NULL DEFAULT 0,
  people TEXT NOT NULL DEFAULT '', summary TEXT NOT NULL DEFAULT '', file TEXT NOT NULL DEFAULT '');
CREATE TABLE notes(id INTEGER PRIMARY KEY, meeting INTEGER NOT NULL, at INTEGER NOT NULL, kind TEXT NOT NULL, text TEXT NOT NULL);
"""


def check(path, before):
    db = sqlite3.connect(path)
    one = lambda q: db.execute(q).fetchone()[0]
    rows = "SELECT id, start, end, text, person, voice FROM lines"
    was, now = set(sqlite3.connect(before).execute(rows)), set(db.execute(rows))
    stray = one("SELECT count(*) FROM lines WHERE conv NOT IN (SELECT id FROM conversations)")
    unfound = one("SELECT count(*) FROM lines WHERE id NOT IN (SELECT docid FROM lines_fts)")
    print("lines: %d before, %d of them as they were; %d without a conversation, %d not in the search" % (len(was), len(was & now), stray, unfound))
    version = one("PRAGMA user_version")
    convs, left = one("SELECT count(*) FROM conversations"), one("SELECT count(*) FROM conversations WHERE noted = 0")
    moments, memories = one("SELECT count(*) FROM moments"), one("SELECT count(*) FROM memories")
    lost = one("SELECT count(*) FROM memories WHERE line NOT IN (SELECT id FROM lines) OR moment NOT IN (SELECT id FROM moments)")
    print("version %d: %d conversations (%d not written up), %d chapters, %d notes (%d without their line or chapter)"
          % (version, convs, left, moments, memories, lost))
    for title, gist in db.execute("SELECT title, gist FROM moments ORDER BY started"):
        print("  %s: %s" % (title, gist))
    return version >= 5 and convs == 6 and left == 0 and moments == 6 and memories >= 15 and lost == 0 and was <= now and stray == unfound == 0


def main():
    if sys.argv[1] == "check":
        sys.exit(0 if check(sys.argv[2], sys.argv[3]) else 1)
    talks, out = sys.argv[1], sys.argv[2]
    zone = datetime.datetime.strptime(sys.argv[3] if len(sys.argv) > 3 else "+0000", "%z").tzinfo
    os.makedirs(out, exist_ok=True)
    found = []
    for line in open(talks, encoding="utf-8"):
        line = line.rstrip("\n")
        if line.startswith("== "):
            found.append((line[3:].split("|")[0].strip(), [], []))
        elif line[:1].isdigit():
            clock, rest = line.split(" ", 1)
            who, text = rest.split(": ", 1)
            found[-1][1].append((clock, who, text))
        elif line.startswith("="):
            found[-1][2].append(line[2:])
    yesterday = datetime.datetime.now(zone).date() - datetime.timedelta(days=1)
    path = os.path.join(out, "listen.db")
    if os.path.exists(path):
        os.remove(path)
    db = sqlite3.connect(path)
    db.executescript(SCHEMA)
    people, voices, conv, n = {}, {}, 0, 0
    for k, (name, lines, _) in enumerate(found):
        alone = name == "kitchen"
        day = yesterday - datetime.timedelta(days=2 * (len(found) - 1 - k))
        for i, (clock, who, text) in enumerate(lines):
            n += 1
            h, m = map(int, clock.split(":"))
            start = int(datetime.datetime.combine(day, datetime.time(h, m, n % 3 * 15), zone).timestamp() * 1000)
            if i == 0 or alone:
                conv += 1
                db.execute("INSERT INTO conversations(id, started, ended) VALUES(?, ?, ?)", (conv, start, start + 4000))
            person = voice = ""
            if who.startswith("Voice "):
                voice = voices.setdefault(who, "v" + who[6:])
            else:
                person = "me" if who == "me" else people.setdefault(who, "p%d" % len(people))
            db.execute("UPDATE conversations SET ended = max(ended, ?) WHERE id = ?", (start + 4000, conv))
            db.execute("INSERT INTO lines(id, conv, start, end, text, person, voice) VALUES(?, ?, ?, ?, ?, ?, ?)",
                       (n, conv, start, start + 4000, text, person, voice))
            db.execute("INSERT INTO lines_fts(docid, text) VALUES(?, ?)", (n, text))
    db.execute("INSERT INTO people(id, name, created) VALUES('me', 'You', 1)")
    for name, key in people.items():
        db.execute("INSERT INTO people(id, name, created) VALUES(?, ?, 1)", (key, name))
    for name, key in voices.items():
        db.execute("INSERT INTO voices(id, label, centroid, count, updated) VALUES(?, ?, ?, 1, 1)", (key, name, bytes(2048)))
    db.execute("PRAGMA user_version = 4")
    db.commit()
    db.close()
    with open(os.path.join(out, "memory_answers.txt"), "w", encoding="utf-8") as f:
        for _, lines, answer in found:
            f.write("== %s\n%s\n" % (lines[0][2], "\n".join(answer)))
    print("memory_db: %d talks, %d lines, %d conversations" % (len(found), n, conv))


if __name__ == "__main__":
    main()
