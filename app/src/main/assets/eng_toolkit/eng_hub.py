#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""Engineering Defensive, Forensics, Recon & Intel Correlation Hub for Termux."""
import argparse
import difflib
import hashlib
import json
import os
import re
import sqlite3
from datetime import datetime, timezone

WORKSPACE = os.path.expanduser("~/eng_workspace")
SUBDIRS = [
    "entities",
    "domains",
    "organizations",
    "infrastructure",
    "evidence",
    "reports",
    "exports",
]
RELIABILITY_LEVELS = (
    "Verified",
    "Corroborated",
    "Unverified",
    "Conflicting",
    "Outdated",
    "Inferred",
)
MAGIC_SIGS = [
    (b"%PDF-", "PDF Document"),
    (b"\x89PNG\r\n\x1a\n", "PNG Image"),
    (b"\xff\xd8\xff", "JPEG Image"),
    (b"PK\x03\x04", "ZIP / APK / Office Archive"),
    (b"\x7fELF", "ELF Executable"),
    (b"MZ", "PE / Windows Executable"),
    (b"SQLite format 3\x00", "SQLite 3 Database"),
]


def utc_now():
    return datetime.now(timezone.utc).isoformat()


def get_db_path():
    return os.path.join(WORKSPACE, "intel_hub.db")


def get_conn():
    if not os.path.isfile(get_db_path()):
        init_workspace(quiet=True)
    conn = sqlite3.connect(get_db_path())
    conn.row_factory = sqlite3.Row
    return conn


def log_audit(conn, actor, action):
    conn.execute(
        "INSERT INTO audit_log (actor, action, ts) VALUES (?, ?, ?)",
        (actor, action, utc_now()),
    )


def init_workspace(quiet=False):
    os.makedirs(WORKSPACE, exist_ok=True)
    for d in SUBDIRS:
        os.makedirs(os.path.join(WORKSPACE, d), exist_ok=True)
    db_path = get_db_path()
    conn = sqlite3.connect(db_path)
    conn.executescript("""
        CREATE TABLE IF NOT EXISTS sources (
            id INTEGER PRIMARY KEY AUTOINCREMENT,
            title TEXT NOT NULL,
            url_or_ref TEXT,
            collected_at TEXT NOT NULL
        );
        CREATE TABLE IF NOT EXISTS entities (
            id INTEGER PRIMARY KEY AUTOINCREMENT,
            name TEXT NOT NULL,
            entity_type TEXT NOT NULL,
            notes TEXT
        );
        CREATE TABLE IF NOT EXISTS relationships (
            id INTEGER PRIMARY KEY AUTOINCREMENT,
            source_entity_id INTEGER,
            target_entity_id INTEGER,
            relation TEXT NOT NULL
        );
        CREATE TABLE IF NOT EXISTS evidence (
            id INTEGER PRIMARY KEY AUTOINCREMENT,
            file_path TEXT NOT NULL,
            file_type TEXT,
            sha256 TEXT NOT NULL,
            sha512 TEXT NOT NULL,
            recorded_at TEXT NOT NULL
        );
        CREATE TABLE IF NOT EXISTS timeline_events (
            id INTEGER PRIMARY KEY AUTOINCREMENT,
            event_date TEXT NOT NULL,
            summary TEXT NOT NULL,
            source_id INTEGER,
            reliability TEXT NOT NULL
        );
        CREATE TABLE IF NOT EXISTS notes (
            id INTEGER PRIMARY KEY AUTOINCREMENT,
            topic TEXT NOT NULL,
            content TEXT NOT NULL,
            updated_at TEXT NOT NULL
        );
        CREATE TABLE IF NOT EXISTS audit_log (
            id INTEGER PRIMARY KEY AUTOINCREMENT,
            actor TEXT NOT NULL,
            action TEXT NOT NULL,
            ts TEXT NOT NULL
        );
    """)
    conn.commit()
    conn.close()
    if not quiet:
        print(f"Workspace initialized at {WORKSPACE}")


def detect_magic(path):
    with open(path, "rb") as f:
        head = f.read(32)
    for sig, label in MAGIC_SIGS:
        if head.startswith(sig):
            return label
    return "Text or Unknown Binary"


def compute_file_info(path):
    if not os.path.isfile(path):
        raise FileNotFoundError(f"File not found: {path}")
    h256 = hashlib.sha256()
    h512 = hashlib.sha512()
    with open(path, "rb") as f:
        for chunk in iter(lambda: f.read(65536), b""):
            h256.update(chunk)
            h512.update(chunk)
    st = os.stat(path)
    return {
        "file": os.path.basename(path),
        "path": os.path.abspath(path),
        "size_bytes": st.st_size,
        "magic_type": detect_magic(path),
        "sha256": h256.hexdigest(),
        "sha512": h512.hexdigest(),
        "mtime_utc": datetime.fromtimestamp(st.st_mtime, timezone.utc).isoformat(),
    }


def inspect_file(path):
    print(json.dumps(compute_file_info(path), ensure_ascii=False, indent=2))


def diff_files(file_a, file_b):
    with open(file_a, encoding="utf-8", errors="replace") as fa:
        lines_a = fa.readlines()
    with open(file_b, encoding="utf-8", errors="replace") as fb:
        lines_b = fb.readlines()
    diff = difflib.unified_diff(lines_a, lines_b, fromfile=file_a, tofile=file_b)
    print("".join(diff) or "No differences found.")


def defang_ioc(value):
    value = re.sub(r"^https?://", lambda m: m.group(0).replace("http", "hxxp"), value, flags=re.I)
    return value.replace(".", "[.]")


def analyze_ioc(value):
    kind = "unknown"
    if re.fullmatch(r"\d{1,3}(?:\.\d{1,3}){3}", value):
        kind = "IPv4"
    elif re.fullmatch(r"[A-Fa-f0-9]{64}", value):
        kind = "SHA-256"
    elif re.fullmatch(r"[A-Fa-f0-9]{32}", value):
        kind = "MD5"
    elif re.match(r"^CVE-\d{4}-\d{4,}$", value, re.I):
        kind = "CVE"
    elif value.startswith(("http://", "https://")):
        kind = "URL"
    elif "." in value:
        kind = "Domain"
    print(json.dumps({
        "raw_input": value,
        "ioc_type": kind,
        "defanged": defang_ioc(value) if kind in ("IPv4", "URL", "Domain") else value,
        "mode": "defensive_read_only",
    }, ensure_ascii=False, indent=2))


def add_source(title, ref):
    conn = get_conn()
    cur = conn.execute(
        "INSERT INTO sources (title, url_or_ref, collected_at) VALUES (?, ?, ?)",
        (title, ref, utc_now()),
    )
    log_audit(conn, "cli", f"add-source id={cur.lastrowid} title={title}")
    conn.commit()
    row_id = cur.lastrowid
    conn.close()
    print(json.dumps({"id": row_id, "title": title, "url_or_ref": ref}, ensure_ascii=False, indent=2))


def add_entity(name, entity_type, notes):
    conn = get_conn()
    cur = conn.execute(
        "INSERT INTO entities (name, entity_type, notes) VALUES (?, ?, ?)",
        (name, entity_type, notes),
    )
    log_audit(conn, "cli", f"add-entity id={cur.lastrowid} name={name}")
    conn.commit()
    row_id = cur.lastrowid
    conn.close()
    print(json.dumps({"id": row_id, "name": name, "entity_type": entity_type, "notes": notes}, ensure_ascii=False, indent=2))


def link_entities(source_id, target_id, relation):
    conn = get_conn()
    cur = conn.execute(
        "INSERT INTO relationships (source_entity_id, target_entity_id, relation) VALUES (?, ?, ?)",
        (source_id, target_id, relation),
    )
    log_audit(conn, "cli", f"link id={cur.lastrowid} {source_id}->{target_id} ({relation})")
    conn.commit()
    row_id = cur.lastrowid
    conn.close()
    print(json.dumps({"id": row_id, "source_entity_id": source_id, "target_entity_id": target_id, "relation": relation}, ensure_ascii=False, indent=2))


def record_evidence(path):
    info = compute_file_info(path)
    conn = get_conn()
    ts = utc_now()
    cur = conn.execute(
        "INSERT INTO evidence (file_path, file_type, sha256, sha512, recorded_at) VALUES (?, ?, ?, ?, ?)",
        (info["path"], info["magic_type"], info["sha256"], info["sha512"], ts),
    )
    log_audit(conn, "cli", f"add-evidence id={cur.lastrowid} sha256={info['sha256']}")
    conn.commit()
    info["evidence_id"] = cur.lastrowid
    info["recorded_at"] = ts
    conn.close()
    print(json.dumps(info, ensure_ascii=False, indent=2))


def add_event(event_date, summary, source_id, reliability):
    conn = get_conn()
    cur = conn.execute(
        "INSERT INTO timeline_events (event_date, summary, source_id, reliability) VALUES (?, ?, ?, ?)",
        (event_date, summary, source_id, reliability),
    )
    log_audit(conn, "cli", f"add-event id={cur.lastrowid} reliability={reliability}")
    conn.commit()
    row_id = cur.lastrowid
    conn.close()
    print(json.dumps({
        "id": row_id,
        "event_date": event_date,
        "summary": summary,
        "source_id": source_id,
        "reliability": reliability,
    }, ensure_ascii=False, indent=2))


def add_note(topic, content):
    conn = get_conn()
    ts = utc_now()
    cur = conn.execute(
        "INSERT INTO notes (topic, content, updated_at) VALUES (?, ?, ?)",
        (topic, content, ts),
    )
    log_audit(conn, "cli", f"add-note id={cur.lastrowid} topic={topic}")
    conn.commit()
    row_id = cur.lastrowid
    conn.close()
    print(json.dumps({"id": row_id, "topic": topic, "updated_at": ts}, ensure_ascii=False, indent=2))


def search_hub(query):
    conn = get_conn()
    like = f"%{query}%"
    results = {
        "query": query,
        "sources": [dict(r) for r in conn.execute("SELECT * FROM sources WHERE title LIKE ? OR url_or_ref LIKE ?", (like, like))],
        "entities": [dict(r) for r in conn.execute("SELECT * FROM entities WHERE name LIKE ? OR entity_type LIKE ? OR notes LIKE ?", (like, like, like))],
        "evidence": [dict(r) for r in conn.execute("SELECT * FROM evidence WHERE file_path LIKE ? OR sha256 LIKE ? OR file_type LIKE ?", (like, like, like))],
        "timeline_events": [dict(r) for r in conn.execute("SELECT * FROM timeline_events WHERE event_date LIKE ? OR summary LIKE ?", (like, like))],
        "notes": [dict(r) for r in conn.execute("SELECT * FROM notes WHERE topic LIKE ? OR content LIKE ?", (like, like))],
    }
    conn.close()
    print(json.dumps(results, ensure_ascii=False, indent=2))


def show_status():
    conn = get_conn()
    counts = {}
    for table in ("sources", "entities", "relationships", "evidence", "timeline_events", "notes", "audit_log"):
        counts[table] = conn.execute(f"SELECT COUNT(*) FROM {table}").fetchone()[0]
    conn.close()
    print(json.dumps({"workspace": WORKSPACE, "db": get_db_path(), "counts": counts}, ensure_ascii=False, indent=2))


def export_report(out_path=None):
    conn = get_conn()
    payload = {
        "exported_at_utc": utc_now(),
        "workspace": WORKSPACE,
        "sources": [dict(r) for r in conn.execute("SELECT * FROM sources ORDER BY id")],
        "entities": [dict(r) for r in conn.execute("SELECT * FROM entities ORDER BY id")],
        "relationships": [dict(r) for r in conn.execute("SELECT * FROM relationships ORDER BY id")],
        "evidence": [dict(r) for r in conn.execute("SELECT * FROM evidence ORDER BY id")],
        "timeline_events": [dict(r) for r in conn.execute("SELECT * FROM timeline_events ORDER BY event_date, id")],
        "notes": [dict(r) for r in conn.execute("SELECT * FROM notes ORDER BY id")],
    }
    log_audit(conn, "cli", "export-report")
    conn.commit()
    conn.close()
    if not out_path:
        stamp = datetime.now(timezone.utc).strftime("%Y%m%d_%H%M%S")
        out_path = os.path.join(WORKSPACE, "reports", f"intel_export_{stamp}.json")
    os.makedirs(os.path.dirname(os.path.abspath(out_path)), exist_ok=True)
    with open(out_path, "w", encoding="utf-8") as f:
        json.dump(payload, f, ensure_ascii=False, indent=2)
    print(json.dumps({"exported_to": out_path}, ensure_ascii=False, indent=2))


def main():
    parser = argparse.ArgumentParser(description="Termux Engineers Defensive & Intel Hub")
    sub = parser.add_subparsers(dest="cmd", required=True)

    sub.add_parser("init", help="Initialize ~/eng_workspace and SQLite DB")

    p_insp = sub.add_parser("inspect", help="Read-only file hash & magic-byte inspection")
    p_insp.add_argument("path")

    p_diff = sub.add_parser("diff", help="Compare two text file versions")
    p_diff.add_argument("file_a")
    p_diff.add_argument("file_b")

    p_ioc = sub.add_parser("ioc", help="Classify and defang an IOC defensively")
    p_ioc.add_argument("value")

    p_src = sub.add_parser("add-source", help="Record an investigation source")
    p_src.add_argument("title")
    p_src.add_argument("--ref", default=None)

    p_ent = sub.add_parser("add-entity", help="Record an entity (domain, host, org, etc.)")
    p_ent.add_argument("name")
    p_ent.add_argument("entity_type")
    p_ent.add_argument("--notes", default="")

    p_lnk = sub.add_parser("link", help="Link two entities by relationship")
    p_lnk.add_argument("source_id", type=int)
    p_lnk.add_argument("target_id", type=int)
    p_lnk.add_argument("relation")

    p_evd = sub.add_parser("add-evidence", help="Hash and register a file in evidence DB")
    p_evd.add_argument("path")

    p_evt = sub.add_parser("add-event", help="Add a timeline event")
    p_evt.add_argument("event_date")
    p_evt.add_argument("summary")
    p_evt.add_argument("--source-id", type=int, default=None)
    p_evt.add_argument("--reliability", choices=RELIABILITY_LEVELS, default="Unverified")

    p_note = sub.add_parser("add-note", help="Record an analyst note")
    p_note.add_argument("topic")
    p_note.add_argument("content")

    p_srch = sub.add_parser("search", help="Search workspace database")
    p_srch.add_argument("query")

    sub.add_parser("status", help="Show workspace and database counts")

    p_exp = sub.add_parser("export", help="Export full intel database as JSON")
    p_exp.add_argument("--out", default=None)

    args = parser.parse_args()
    if args.cmd == "init":
        init_workspace()
    elif args.cmd == "inspect":
        inspect_file(args.path)
    elif args.cmd == "diff":
        diff_files(args.file_a, args.file_b)
    elif args.cmd == "ioc":
        analyze_ioc(args.value)
    elif args.cmd == "add-source":
        add_source(args.title, args.ref)
    elif args.cmd == "add-entity":
        add_entity(args.name, args.entity_type, args.notes)
    elif args.cmd == "link":
        link_entities(args.source_id, args.target_id, args.relation)
    elif args.cmd == "add-evidence":
        record_evidence(args.path)
    elif args.cmd == "add-event":
        add_event(args.event_date, args.summary, args.source_id, args.reliability)
    elif args.cmd == "add-note":
        add_note(args.topic, args.content)
    elif args.cmd == "search":
        search_hub(args.query)
    elif args.cmd == "status":
        show_status()
    elif args.cmd == "export":
        export_report(args.out)


if __name__ == "__main__":
    main()
