"""Flask demo for Serverkit's Python mode: notes in SQLite, a file upload, and FFmpeg.

Pick this folder in Serverkit (Python mode turns on by itself), press Start, open it in the app browser.
`/` is not handled here, so index.html (a plain static file) is served next to the API.
Downloading notes.db directly is blocked: in Python mode, databases are private to the app.
"""
import sqlite3

from flask import Flask, jsonify, request

app = Flask(__name__)


def database():
    db = sqlite3.connect("notes.db")      # relative to this folder's copy inside the app
    db.execute("CREATE TABLE IF NOT EXISTS notes (id INTEGER PRIMARY KEY, text TEXT NOT NULL)")
    return db


def all_notes(db):
    return [row[0] for row in db.execute("SELECT text FROM notes ORDER BY id")]


@app.get("/api/notes")
def list_notes():
    db = database()
    try:
        return jsonify(all_notes(db))
    finally:
        db.close()


@app.post("/api/notes")
def add_note():
    data = request.get_json(silent=True) or {}
    text = str(data.get("text", "")).strip()
    if not text:
        return jsonify(error="text is required"), 400
    db = database()
    try:
        with db:
            db.execute("INSERT INTO notes (text) VALUES (?)", (text,))
        return jsonify(all_notes(db)), 201
    finally:
        db.close()


@app.post("/api/upload")
def upload():
    file = request.files.get("file")
    if file is None or not file.filename:
        return jsonify(error="choose a file"), 400
    return jsonify(name=file.filename, bytes=len(file.read()))


@app.get("/api/ffmpeg")
def ffmpeg():
    try:
        import serverkit_ffmpeg            # only exists inside Serverkit on Android
    except ImportError as e:
        return jsonify(error="FFmpeg bridge not available: %s" % e), 501
    return jsonify(version=serverkit_ffmpeg.run(["-version"]).split("\n")[0])
