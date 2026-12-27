import os
import sqlite3
from contextlib import closing

from flask import Flask, request
from markupsafe import escape

app = Flask(__name__)
DB = os.path.join(os.path.dirname(os.path.abspath(__file__)), "todos.db")


def db():
    con = sqlite3.connect(DB)
    con.execute("CREATE TABLE IF NOT EXISTS todos (id INTEGER PRIMARY KEY, text TEXT NOT NULL)")
    return con


def listing():
    with closing(db()) as con:
        rows = con.execute("SELECT id, text FROM todos ORDER BY id DESC").fetchall()
    # escape() stops what people type from being treated as HTML.
    return "".join(
        f'<li>{escape(text)} <button hx-delete="/todos/{i}" hx-target="#todos">Done</button></li>'
        for i, text in rows
    )


@app.get("/todos")
def todos():
    return listing()


@app.post("/todos")
def add():
    text = request.form.get("text", "").strip()[:200]
    if text:
        with closing(db()) as con, con:
            con.execute("INSERT INTO todos (text) VALUES (?)", (text,))
    return listing()


@app.delete("/todos/<int:todo_id>")
def done(todo_id):
    with closing(db()) as con, con:
        con.execute("DELETE FROM todos WHERE id = ?", (todo_id,))
    return listing()
