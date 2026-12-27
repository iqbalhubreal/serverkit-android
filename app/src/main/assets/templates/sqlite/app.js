import sqlite3InitModule from './lib/sqlite3.mjs';

const $ = id => document.getElementById(id);

try {
  const sqlite3 = await sqlite3InitModule();
  let db, where;
  try {
    db = new sqlite3.oo1.JsStorageDb('local');      // saved in this browser (a few MB at most)
    where = 'saved in this browser';
  } catch (e) {
    db = new sqlite3.oo1.DB(':memory:');
    where = 'in memory only';
  }
  db.exec('CREATE TABLE IF NOT EXISTS notes (id INTEGER PRIMARY KEY, text TEXT NOT NULL)');

  const query = (sql, bind) => db.exec({ sql, bind, rowMode: 'object', returnValue: 'resultRows' });

  function refresh() {
    $('notes').replaceChildren(...query('SELECT text FROM notes ORDER BY id DESC').map(row => {
      const li = document.createElement('li');
      li.textContent = row.text;
      return li;
    }));
  }

  $('add').onsubmit = event => {
    event.preventDefault();
    const text = $('text').value.trim();
    if (!text) return;
    query('INSERT INTO notes (text) VALUES (?)', [text]);
    $('text').value = '';
    refresh();
  };

  $('run').onclick = () => {
    try {
      const rows = query($('sql').value);
      $('out').textContent = rows.length ? rows.map(r => JSON.stringify(r)).join('\n') : 'Done (no rows).';
      refresh();
    } catch (e) {
      $('out').textContent = e.message;
    }
  };

  $('status').textContent = 'SQLite ' + sqlite3.version.libVersion + ', ' + where + '.';
  refresh();
} catch (e) {
  $('status').textContent = 'SQLite could not start: ' + e.message;
}
