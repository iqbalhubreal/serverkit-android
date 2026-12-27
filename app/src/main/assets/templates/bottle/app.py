import os
import sqlite3
from contextlib import closing

from bottle import Bottle, request

app = Bottle()
DB = os.path.join(os.path.dirname(os.path.abspath(__file__)), "notes.db")


def db():
    con = sqlite3.connect(DB)
    con.execute("CREATE TABLE IF NOT EXISTS notes (id INTEGER PRIMARY KEY, text TEXT NOT NULL)")
    return con


def all_notes():
    with closing(db()) as con:
        rows = con.execute("SELECT text FROM notes ORDER BY id DESC").fetchall()
    return {"notes": [text for (text,) in rows]}


@app.get("/api/notes")
def notes():
    return all_notes()


@app.post("/api/notes")
def add():
    data = request.json
    text = str(data.get("text", "") if isinstance(data, dict) else "").strip()[:200]
    if text:
        with closing(db()) as con, con:
            con.execute("INSERT INTO notes (text) VALUES (?)", (text,))
    return all_notes()
