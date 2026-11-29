"""Tiny Flask demo for Serverkit's Python mode.

Pick this folder in Serverkit, turn on "Python backend", press Start, open it in the app browser.
`/` is not handled here, so index.html (a plain static file) is served next to the API.
"""
from flask import Flask, jsonify, request

app = Flask(__name__)
notes = []


@app.get("/api/hello")
def hello():
    return jsonify(msg="hello from Python on your phone")


@app.get("/api/notes")
def list_notes():
    return jsonify(notes)


@app.post("/api/notes")
def add_note():
    data = request.get_json(silent=True) or {}
    text = str(data.get("text", "")).strip()
    if not text:
        return jsonify(error="text is required"), 400
    notes.append(text)
    return jsonify(notes), 201
