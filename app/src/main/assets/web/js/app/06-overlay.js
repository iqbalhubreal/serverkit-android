/* Full-screen views: project files, text editor, Python log */
"use strict";

var Overlay = (function(){
  // The code editor holds listeners of its own, so let go of it when its screen goes away.
  function release(){ if (S.overlay && S.overlay.editor) S.overlay.editor.destroy(); }
  function show(state, kids){
    release();
    S.overlay = state;
    var el = $('#overlay');
    el.replaceChildren.apply(el, kids);
    el.hidden = false;
  }
  function close(){
    release();
    S.overlay = null;
    $('#overlay').hidden = true;
    $('#overlay').replaceChildren();
  }
  function bar(title, actions){
    return h('div', { class: 'bar' },
      h('button', { class: 'btn ghost small', onclick: back }, 'Back'),
      h('h2', { text: title }), actions);
  }
  function join(dir, name){ return dir ? dir + '/' + name : name; }
  function parent(path){ return path.indexOf('/') < 0 ? '' : path.slice(0, path.lastIndexOf('/')); }

  // Anything else (images, models, video…) opens its details page instead of the text editor.
  var TEXT_FILE = /(\.(html?|css|m?js|jsx|tsx?|json|map|webmanifest|txt|md|svg|xml|csv|py|sql|ya?ml|toml|ini|cfg|env|sh|gltf|wat)|^[^.]+|^\.[^.]+)$/i;

  function showing(view, id, path){
    var o = S.overlay;
    return !!o && o.view === view && o.id === id && o.path === path;
  }

  function files(id, path){
    Engine.listFiles(id, path).then(function(r){
      var rows = r.items.map(function(f){
        var full = join(path, f.name);
        return h('div', { class: 'filerow' },
          h('button', { class: 'open', onclick: function(){
            if (f.dir) files(id, full);
            else if (TEXT_FILE.test(f.name)) edit(id, full);
            else info(id, full, f);
          } },
            icon(f.dir ? 'folder' : 'file'), h('span', { class: 'grow name', text: f.name }),
            h('span', { class: 'meta', text: f.dir ? '' : formatBytes(f.size) })),
          h('button', { class: 'icon-btn more', 'aria-label': 'Options for ' + f.name,
            onclick: function(){ info(id, full, f); } }, '\u22ee'));
      });
      var tool = function(label, fn, kind){ return h('button', { class: 'btn small ' + (kind || 'ghost'), onclick: fn }, label); };
      var tools = h('div', { class: 'tools' },
        tool('Import', function(){ importInto(id, path); }, 'primary'),
        tool('New file', function(){ newFile(id, path); }),
        tool('New folder', function(){ newFolder(id, path); }));
      show({ view: 'files', id: id, path: path },
        [bar(path || 'Project files', null), tools,
          h('div', { class: 'scroll' }, rows.length ? rows : h('p', { class: 'muted', text: 'Empty folder.' }))]);
    }).catch(fail('Could not list files'));
  }

  // Refresh after a slow action, but only if the person is still looking at that folder.
  function refresh(id, path){ if (showing('files', id, path)) files(id, path); }

  function importInto(id, path){
    Engine.importFiles(id, path).then(function(r){
      if (!r.count) return;
      toast('Added ' + r.count + (r.count === 1 ? ' file' : ' files'));
      refresh(id, path);
    }).catch(function(e){ fail('Could not import')(e); refresh(id, path); });
  }

  function newFile(id, path){
    var name = (prompt('New file name, for example style.css or js/app.js') || '').trim();
    if (!name) return;
    var full = join(path, name);
    // Never empty an existing file by "creating" it again.
    Engine.readFile(id, full).then(function(){ edit(id, full); }, function(e){
      if (!/not found/i.test(e.message)) return toast(e.message);
      Engine.writeFile(id, full, '').then(function(){ edit(id, full); }).catch(fail('Could not create'));
    });
  }

  function newFolder(id, path){
    var name = (prompt('New folder name, for example images') || '').trim();
    if (!name) return;
    if (name.indexOf('/') >= 0) return toast('A folder name cannot contain /');
    Engine.makeFolder(id, join(path, name)).then(function(){ refresh(id, path); }).catch(fail('Could not create the folder'));
  }

  // One file or folder: preview and everything that can be done with it.
  function info(id, path, f){
    var dir = parent(path);
    var state = { view: 'info', id: id, path: path, item: f };
    var preview = h('div', { class: 'preview' });
    var action = function(label, fn, kind){ return h('button', { class: 'btn wide ' + (kind || 'ghost'), onclick: fn }, label); };
    var moveTo = function(to){
      return Engine.moveFile(id, path, to).then(function(){ files(id, parent(to)); }).catch(fail('Could not move it'));
    };
    show(state, [bar(f.name, null), h('div', { class: 'scroll actions-list' },
      preview,
      h('p', { class: 'meta', text: (f.dir ? 'Folder' : formatBytes(f.size)) + ' \u00b7 ' + path }),
      !f.dir && /\.py$/i.test(f.name) ? action('Run script', function(){ run(id, path, ''); }, 'primary') : null,
      !f.dir && TEXT_FILE.test(f.name) ? action('Edit text', function(){ edit(id, path); }) : null,
      action('Rename', function(){
        var name = (prompt('New name', f.name) || '').trim();
        if (!name || name === f.name) return;
        if (name.indexOf('/') >= 0) return toast('Use Move to change folders');
        moveTo(join(dir, name));
      }),
      action('Move to folder', function(){ chooseFolder(id, path, f); }),
      f.dir ? null : action('Replace with another file', function(){
        Engine.replaceFile(id, path).then(function(r){
          if (!r.replaced) return;
          toast('Replaced');
          if (showing('info', id, path)) Engine.listFiles(id, dir).then(function(list){
            list.items.forEach(function(item){ if (item.name === f.name) info(id, path, item); });
          });
        }).catch(fail('Could not replace the file'));
      }),
      f.dir ? null : action('Save to phone', function(){
        Engine.saveFile(id, path).then(function(r){ if (r.saved) toast('Saved'); }).catch(fail('Could not save'));
      }),
      action('Copy path', function(){ Engine.copy(path).then(function(){ toast('Copied ' + path); }); }),
      action('Delete', function(){
        if (!confirm('Delete "' + f.name + '"' + (f.dir ? ' and everything in it' : '') + '?')) return;
        Engine.deleteFile(id, path).then(function(){ files(id, dir); }).catch(fail('Could not delete'));
      }, 'ghost danger'))]);
    if (!f.dir) Engine.previewFile(id, path).then(function(r){
      if (r.url && S.overlay === state) preview.appendChild(h('img', { src: r.url, alt: f.name }));
    }).catch(function(){});
  }

  function chooseFolder(id, path, f){
    Engine.listFolders(id).then(function(r){
      var targets = r.folders.filter(function(to){
        return to !== parent(path) && to !== path && to.indexOf(path + '/') !== 0;
      });
      var rows = targets.map(function(to){
        return h('div', { class: 'filerow' }, h('button', { class: 'open', onclick: function(){
          Engine.moveFile(id, path, join(to, f.name)).then(function(){ files(id, to); }).catch(fail('Could not move it'));
        } }, icon('folder'), h('span', { class: 'grow name', text: to || 'Top of project' })));
      });
      show({ view: 'move', id: id, path: path, item: f }, [bar('Move ' + f.name, null),
        h('div', { class: 'scroll' }, rows.length ? rows : h('p', { class: 'muted', text: 'No other folder yet. Make one with New folder.' }))]);
    }).catch(fail('Could not list folders'));
  }

  // Keys that are slow to reach on a phone keyboard.
  var SYMBOLS = ['<', '>', '/', '=', '"', "'", '(', ')', '{', '}', '[', ']', ':', ';', '_', '#', '.', ','];

  function edit(id, path){
    Engine.readFile(id, path).then(function(r){
      var state = { view: 'edit', id: id, path: path, dirty: false };
      var host = h('div', { class: 'editorhost' });
      var editor = window.CodeEditor.create(host, { text: r.text, path: path,
        onChange: function(){ state.dirty = editor.changed(); } });
      var store = function(){
        return Engine.writeFile(id, path, editor.getText()).then(function(){ state.dirty = false; });
      };
      var save = h('button', { class: 'btn primary small', onclick: function(){
        store().then(function(){
          toast('Saved');
          if (S.overlay === state) files(id, parent(path));
        }).catch(fail('Could not save'));
      } }, 'Save');
      var actions = [save];
      if (/\.py$/i.test(path)) actions.unshift(h('button', { class: 'btn ghost small', onclick: function(){
        (state.dirty ? store() : Promise.resolve()).then(function(){ run(id, path, ''); }).catch(fail('Could not save'));
      } }, 'Run'));
      // Preventing mousedown leaves the cursor, and the phone keyboard, where they are.
      var key = function(label, name, action, cls){
        return h('button', { class: cls, type: 'button', 'aria-label': name,
          onmousedown: function(e){ e.preventDefault(); }, onclick: action }, label);
      };
      var command = function(label, name, which, cls){ return key(label, name, function(){ editor.run(which); }, cls); };
      var tools = h('div', { class: 'tools' },
        command('Undo', 'Undo', 'undo', 'btn ghost small'),
        command('Redo', 'Redo', 'redo', 'btn ghost small'),
        command('Find', 'Find and replace', 'search', 'btn ghost small'));
      var keys = h('div', { class: 'keys' },
        command('Tab', 'Tab', 'tab'),
        command('\u2190', 'Cursor left', 'left'), command('\u2192', 'Cursor right', 'right'),
        command('\u2191', 'Cursor up', 'up'), command('\u2193', 'Cursor down', 'down'),
        SYMBOLS.map(function(c){ return key(c, c, function(){ editor.insert(c); }); }));
      show(state, [bar(path, actions), tools, host, keys]);
      state.editor = editor;
    }).catch(fail('Could not open the file'));
  }

  // ---- running a script ----
  function run(id, path, args){
    Engine.scriptStart(id, path, args).then(function(){
      S.script = { id: id, path: path, name: path.split('/').pop(), args: args };
      changed();
      output();
    }).catch(function(e){
      fail('Could not run the script')(e);
      if (/already running/i.test((e && e.message) || '')) output();
    });
  }

  // ---- Python packages ----
  function packages(){
    var state = { view: 'packages' };
    var field = h('input', { type: 'text', class: 'runfield', placeholder: 'Package name, e.g. requests',
      autocapitalize: 'off', autocomplete: 'off', autocorrect: 'off', spellcheck: 'false' });
    var list = h('div', { class: 'scroll' }, h('p', { class: 'muted', text: 'Loading…' }));
    var form = h('form', { class: 'runrow', onsubmit: function(e){
      e.preventDefault();
      var spec = field.value.trim();
      if (!spec) return;
      Engine.pipInstall(spec).then(function(){
        S.script = { name: 'pip install ' + spec, job: true };
        changed();
        output();
      }).catch(function(err){
        fail('Could not install')(err);
        if (/already running/i.test((err && err.message) || '')) output();
      });
    } }, field, h('button', { class: 'btn primary small', type: 'submit' }, 'Install'));
    show(state, [bar('Python packages', null), form,
      h('p', { class: 'meta', text: 'Works for pure-Python packages and for those with a ready-made Android build. Nothing is compiled on the phone.' }),
      list]);
    Engine.pipList().then(function(r){
      if (S.overlay !== state) return;
      var rows = r.installed.map(function(p){
        return h('div', { class: 'filerow' },
          h('div', { class: 'grow pkg' }, h('span', { class: 'name', text: p.name }), h('span', { class: 'meta', text: p.version })),
          h('button', { class: 'btn ghost small danger', onclick: function(){
            if (!confirm('Remove ' + p.name + '?')) return;
            Engine.pipRemove(p.name).then(packages).catch(fail('Could not remove'));
          } }, 'Remove'));
      });
      list.textContent = '';
      (rows.length ? rows : [h('p', { class: 'muted', text: 'Nothing added yet.' })]).forEach(function(n){ list.appendChild(n); });
      list.appendChild(h('p', { class: 'meta', text: 'Built in: ' + r.builtIn.map(function(p){ return p.name + ' ' + p.version; }).join(', ') }));
    }).catch(fail('Could not list packages'));
  }

  function output(){
    var script = S.script;
    if (!script) return;
    var state = { view: 'run', id: script.id, path: script.path, job: script.job, next: 0, text: '', running: null };
    var pre = h('pre', { class: 'pylog', text: '' });
    var note = h('p', { class: 'meta', text: 'Starting…' });
    var field = h('input', { type: 'text', class: 'runfield', autocapitalize: 'off', autocomplete: 'off', autocorrect: 'off', spellcheck: 'false' });
    var go = h('button', { class: 'btn primary small', type: 'submit' }, 'Send');
    var stop = h('button', { class: 'btn ghost small danger', onclick: function(){ Engine.scriptStop().catch(fail('Could not stop')); } }, 'Stop');
    var form = h('form', { class: 'runrow', onsubmit: function(e){
      e.preventDefault();
      if (state.running) {
        Engine.scriptInput(field.value).then(function(){ field.value = ''; }).catch(fail('Could not send'));
      } else run(state.id, state.path, field.value);
    } }, field, go);
    show(state, [bar(script.name, stop), note, pre, form]);

    // Only the parts that changed are touched, so typing is not interrupted.
    function mode(running){
      if (state.running === running) return;
      state.running = running;
      stop.hidden = !running;
      form.hidden = !!script.job;               // installing takes no input
      go.textContent = running ? 'Send' : 'Run again';
      field.value = running ? '' : (script.args || '');
      field.placeholder = running ? 'Type here when the script asks' : 'Arguments (optional)';
    }
    function poll(){
      if (S.overlay !== state) return;
      Engine.scriptStatus(state.next).then(function(r){
        if (S.overlay !== state) return;
        var bottom = pre.scrollHeight - pre.scrollTop - pre.clientHeight < 40;
        state.next = r.next;
        if (r.text) {
          state.text = (state.text + r.text).slice(-200000);
          // A carriage return redraws the line, which is how progress bars work.
          pre.textContent = state.text.replace(/[^\n]*\r(?!\n)/g, '');
          if (bottom) pre.scrollTop = pre.scrollHeight;
        }
        mode(r.running);
        note.textContent = !r.running ? 'Not running.' : r.waiting ? 'Waiting for your input.' : 'Running. You can leave this screen.';
        if (r.running) setTimeout(poll, 400);
      }).catch(fail('Could not read the output'));
    }
    poll();
  }

  function pythonLog(){
    Engine.pythonLogs().then(function(r){
      var pre = h('pre', { class: 'pylog', text: r.text || 'Nothing printed yet. print() output and errors from your app appear here.' });
      show({ view: 'log' }, [bar('Python log', [
        h('button', { class: 'btn ghost small', onclick: pythonLog }, 'Refresh'),
        h('button', { class: 'btn ghost small', onclick: function(){ Engine.copy(r.text).then(function(){ toast('Copied'); }); } }, 'Copy'),
        h('button', { class: 'btn ghost small', onclick: function(){ Engine.clearPythonLogs().then(pythonLog); } }, 'Clear')
      ]), pre]);
      pre.scrollTop = pre.scrollHeight;
    }).catch(fail('Could not read the log'));
  }

  function back(){
    var o = S.overlay;
    if (!o) return false;
    if (o.view === 'edit') {
      if (!o.dirty || confirm('Discard unsaved changes?')) files(o.id, parent(o.path));
    } else if (o.view === 'info' || (o.view === 'run' && o.id)) files(o.id, parent(o.path));
    else if (o.view === 'run' && o.job) packages();
    else if (o.view === 'move') info(o.id, o.path, o.item);
    else if (o.view === 'files' && o.path) files(o.id, parent(o.path));
    else close();
    return true;
  }
  window.__back = back;     // Android's back button

  return { files: files, packages: packages, output: output, pythonLog: pythonLog, close: close };
})();
