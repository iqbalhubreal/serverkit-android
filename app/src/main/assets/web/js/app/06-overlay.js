/* Full-screen views: project files, text editor, Python log */
"use strict";

var Overlay = (function(){
  function show(state, kids){
    S.overlay = state;
    var el = $('#overlay');
    el.replaceChildren.apply(el, kids);
    el.hidden = false;
  }
  function close(){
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

  function files(id, path){
    Engine.listFiles(id, path).then(function(r){
      var rows = r.items.map(function(f){
        var full = join(path, f.name);
        return h('div', { class: 'filerow' },
          h('button', { class: 'open', onclick: function(){ if (f.dir) files(id, full); else edit(id, full); } },
            icon(f.dir ? 'folder' : 'file'), h('span', { class: 'grow name', text: f.name }),
            h('span', { class: 'meta', text: f.dir ? '' : formatBytes(f.size) })),
          h('button', { class: 'icon-btn', 'aria-label': 'Delete ' + f.name, onclick: function(){
            if (!confirm('Delete "' + f.name + '"' + (f.dir ? ' and everything in it' : '') + '?')) return;
            Engine.deleteFile(id, full).then(function(){ files(id, path); }).catch(fail('Could not delete'));
          } }, icon('trash')));
      });
      var add = h('button', { class: 'btn primary small', onclick: function(){
        var name = (prompt('New file name, for example style.css or js/app.js') || '').trim();
        if (!name) return;
        var full = join(path, name);
        // Never empty an existing file by "creating" it again.
        Engine.readFile(id, full).then(function(){ edit(id, full); }, function(e){
          if (!/not found/i.test(e.message)) return toast(e.message);
          Engine.writeFile(id, full, '').then(function(){ edit(id, full); }).catch(fail('Could not create'));
        });
      } }, 'New file');
      show({ view: 'files', id: id, path: path },
        [bar(path || 'Project files', add), h('div', { class: 'scroll' }, rows.length ? rows : h('p', { class: 'muted', text: 'Empty folder.' }))]);
    }).catch(fail('Could not list files'));
  }

  function edit(id, path){
    Engine.readFile(id, path).then(function(r){
      var state = { view: 'edit', id: id, path: path, dirty: false };
      var area = h('textarea', { class: 'editor', 'aria-label': path, spellcheck: 'false', autocapitalize: 'off',
        autocomplete: 'off', autocorrect: 'off', oninput: function(){ state.dirty = true; } });
      area.value = r.text;
      var save = h('button', { class: 'btn primary small', onclick: function(){
        Engine.writeFile(id, path, area.value).then(function(){ state.dirty = false; toast('Saved'); }).catch(fail('Could not save'));
      } }, 'Save');
      show(state, [bar(path, save), area]);
    }).catch(fail('Could not open the file'));
  }

  var TEMPLATES = [
    ['Web pages', [
      ['html', 'HTML', 'One page to start from'],
      ['react', 'React', 'JSX compiled in the browser'],
      ['vue', 'Vue', 'Vue 3 without a build step'],
      ['tailwind', 'Tailwind CSS', 'Utility classes, built in the browser'],
      ['pwa', 'PWA', 'Installable, works with the server off']]],
    ['WebAssembly', [
      ['sqlite', 'SQLite WASM', 'A database inside the page'],
      ['wasm', 'WASM demo', 'Smallest possible module']]],
    ['Python server', [
      ['flask', 'Flask', 'JSON API and a page'],
      ['bottle', 'Bottle', 'Small API with SQLite'],
      ['htmx', 'HTMX', 'Server sends HTML, with Flask']]]
  ];

  function templates(id){
    var groups = TEMPLATES.map(function(g){
      return [h('h3', { class: 'group', text: g[0] })].concat(g[1].map(function(t){
        return h('button', { class: 'tpl', onclick: function(){
          if (Actions.createTemplate(id, t[0])) close();
        } }, h('b', { text: t[1] }), h('span', { class: 'meta', text: t[2] }));
      }));
    });
    show({ view: 'templates' }, [bar('New from template', null),
      h('div', { class: 'scroll' }, [].concat.apply([], groups))]);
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
    } else if (o.view === 'files' && o.path) files(o.id, parent(o.path));
    else close();
    return true;
  }
  window.__back = back;     // Android's back button

  return { files: files, templates: templates, pythonLog: pythonLog, close: close };
})();
