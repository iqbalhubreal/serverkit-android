/* Views: everything is built with h(), so names and paths are always plain text */
"use strict";

function renderChrome(){
  var running = runningServers().length;
  $('#top').replaceChildren(
    h('div', { class: 'brand' }, h('span', { class: 'brand-dot' }), 'Serverkit'),
    h('button', { class: 'btn small' + (running ? ' primary' : ''), disabled: !running, onclick: function(){ Actions.openBrowser(); } },
      icon('globe'), ' Browser' + (running ? ' (' + running + ')' : '')));
}

function renderMain(){
  renderChrome();
  var kids = S.servers.map(serverCard);
  if (!S.servers.length) {
    kids.push(h('section', { class: 'card center' },
      h('h2', null, 'No servers yet'),
      h('p', { class: 'muted' }, 'Add a server, then choose a folder, a ZIP or a template. You can run several at once.')));
  }
  kids.push(h('button', { class: 'btn primary wide', onclick: Actions.addServer }, icon('plus'), ' Add server'));
  kids.push(h('div', { class: 'actions' },
    h('button', { class: 'btn ghost small', onclick: Actions.exportConfigs }, 'Export settings'),
    h('button', { class: 'btn ghost small', onclick: Actions.importConfigs }, 'Import settings')));
  $('#main').replaceChildren(h('div', { class: 'stack' }, kids));
  renderLogs();
}

function switchRow(s, key, label, hint, extraClass){
  var disabled = (key === 'lan' || key === 'autoPort' || key === 'python') && (s.running || s.starting);
  return h('label', { class: 'sw' + (disabled ? ' off' : '') + (extraClass ? ' ' + extraClass : '') },
    h('span', null, h('b', { text: label }), hint ? h('small', { text: hint }) : null),
    h('input', { type: 'checkbox', role: 'switch', checked: s[key], disabled: disabled,
      onchange: function(e){ Actions.setFlag(s.id, key, e.target.checked); } }));
}

function button(label, onclick, cls){
  return h('button', { class: 'btn ' + (cls || 'ghost'), onclick: onclick }, label);
}

function sourcePanel(s){
  var template = function(name, id){ return button(name, function(){ Actions.createTemplate(s.id, id); }, 'ghost small'); };
  return h('div', { class: 'panel' },
    h('div', { class: 'actions' },
      h('button', { class: 'btn', onclick: function(){ Actions.pickFolder(s.id); } }, icon('folder'), ' Folder'),
      h('button', { class: 'btn ghost', onclick: function(){ Actions.pickFiles(s.id); } }, icon('file'), ' Files'),
      button('ZIP', function(){ Actions.importZip(s.id); })),
    h('div', { class: 'actions' },
      h('span', { class: 'meta', text: 'Start from a template:' }),
      template('HTML', 'html'), template('WASM', 'wasm'), template('Flask', 'flask')),
    s.root ? h('button', { class: 'link', onclick: function(){ Actions.clearRoot(s.id); } }, 'Clear selection') : null);
}

function serverCard(s){
  var locked = s.running || s.starting;
  var local = s.root && s.root.type === 'local';
  var rootMeta = !s.root ? 'Folder, files, ZIP or template' :
    s.root.type === 'files' ? 'Individual files' : local ? 'Saved in the app' : 'Folder';

  var head = h('div', { class: 'card-head' },
    h('input', { class: 'title-input', type: 'text', value: s.name, maxlength: '40', 'aria-label': 'Server name',
      onchange: function(e){ Actions.setName(s.id, e.target.value); } }),
    h('span', { class: 'chip ' + (s.running ? 'on' : 'off'), text: s.running ? 'Running :' + s.actualPort : 'Stopped' }));

  var source = h('div', { class: 'source' },
    h('div', { class: 'badge' }, icon(s.root && s.root.type === 'files' ? 'file' : 'folder')),
    h('div', { class: 'grow' },
      h('div', { class: 'name', text: s.root ? s.root.name : 'Nothing selected' }),
      h('div', { class: 'meta', text: rootMeta })),
    !locked ? button(s.picking ? 'Close' : s.root ? 'Change' : 'Choose',
      function(){ Actions.toggle_(s.id, 'picking'); }, 'ghost small') : null);

  var project = local ? h('div', { class: 'actions' },
    button('Edit files', function(){ Overlay.files(s.id, ''); }, 'ghost small'),
    button('Export ZIP', function(){ Actions.exportProject(s.id); }, 'ghost small')) : null;

  var startBtn = h('button', { class: 'btn ' + (s.running ? 'danger' : 'primary'), disabled: s.starting, onclick: function(){ Actions.toggle(s.id); } },
    s.starting ? 'Starting…' : s.running ? 'Stop server' : 'Start server');

  return h('section', { class: 'card', 'data-id': s.id },
    head, source,
    s.picking && !locked ? sourcePanel(s) : null,
    project,
    switchRow(s, 'python', 'Python backend', s.python ? 'Runs app.py (Flask or any WSGI app).' : null, 'inline'),
    h('div', { class: 'actions' }, startBtn,
      s.starting ? button('Cancel', function(){ Actions.cancelStart(s.id); }, 'danger') : null,
      button(s.expanded ? 'Hide options' : 'Options', function(){ Actions.toggle_(s.id, 'expanded'); })),
    s.error ? h('p', { class: 'error', role: 'alert', text: s.error }) : null,
    s.python ? h('button', { class: 'link', onclick: function(){ Overlay.pythonLog(); } }, 'Python log') : null,
    s.expanded ? optionsBlock(s) : null,
    s.running ? runningBlock(s) : null);
}

function optionsBlock(s){
  var locked = s.running || s.starting;
  return h('div', { class: 'opts' },
    h('div', { class: 'field' },
      h('label', { for: 'port-' + s.id, text: 'Port' }),
      h('input', { id: 'port-' + s.id, class: 'input port', type: 'number', inputmode: 'numeric', min: '1024', max: '65535',
        value: s.port, disabled: locked,
        oninput: function(e){ Actions.setPort(s.id, e.target.value); } }),
      h('span', { class: 'meta', text: '1024 to 65535' })),
    switchRow(s, 'lan', 'Share on Wi-Fi', 'Let other devices on your network open it. Off = only this phone.'),
    s.lan ? switchRow(s, 'pinEnabled', 'Require a PIN', 'Other devices must enter ' + s.pin + '.') : null,
    switchRow(s, 'autoPort', 'Use next port if busy', 'Tries the following ports when this one is taken.'),
    switchRow(s, 'autoStart', 'Start when app opens', null),
    switchRow(s, 'liveReload', 'Live reload', 'Pages reload when a file changes.'),
    switchRow(s, 'spa', 'Single-page app mode', 'Unknown paths return index.html.'),
    switchRow(s, 'cors', 'Allow cross-origin (CORS)', 'Lets any website you visit read this server. Leave off unless needed.'),
    switchRow(s, 'coi', 'Cross-origin isolation (WASM)', 'Adds COOP/COEP headers for SharedArrayBuffer and WASM threads.'),
    switchRow(s, 'listing', 'Folder listings', 'Show a file list when a folder has no index.html.'),
    locked ? null : h('div', { class: 'actions' }, button('Remove server', function(){ Actions.removeServer(s.id); }, 'danger')));
}

function runningBlock(s){
  var lan = lanAddress(s);
  var filter = function(label, errorsOnly){
    return h('button', { class: 'link' + (s.errorsOnly === errorsOnly ? ' sel' : ''), 'aria-pressed': String(s.errorsOnly === errorsOnly),
      onclick: function(){ Actions.logFilter(s.id, errorsOnly); } }, label);
  };
  return h('div', { class: 'running' },
    h('div', { class: 'actions' },
      h('button', { class: 'btn primary', onclick: function(){ Actions.openBrowser(s.id); } }, icon('globe'), ' Open in app browser')),
    h('ul', { class: 'list' }, s.urls.map(function(u){
      return h('li', { class: 'urlrow' },
        h('div', { class: 'grow' }, h('div', { class: 'meta', text: u.label }), h('div', { class: 'url', text: u.url })),
        h('button', { class: 'icon-btn', 'aria-label': 'Copy ' + u.url, onclick: function(){ Actions.copy(u.url); } }, icon('copy')),
        h('button', { class: 'icon-btn', 'aria-label': 'Open ' + u.url + ' in your browser', onclick: function(){ Actions.openExternal(u.url); } }, icon('ext')));
    })),
    !lan ? h('p', { class: 'fine', text: s.lan ? 'No Wi-Fi address found. Connect to Wi-Fi or turn on a hotspot.' : 'Turn on "Share on Wi-Fi" (and restart) to open this from other devices.' }) :
      h('div', { class: 'qrbox' }, s.qr ? qrSvg(s.qr.size, s.qr.data) : null,
        s.pinEnabled ? h('p', null, 'PIN ', h('span', { class: 'pin', text: s.pin })) : null,
        h('p', { class: 'fine', text: 'Scan to open ' + lan + ' on another device.' +
          (s.pinEnabled ? ' Any user name works with the PIN.' : ' Anyone on this network can see these files.') })),
    h('div', { class: 'card-head' }, h('h3', null, 'Requests'),
      h('div', { class: 'seg' }, filter('All', false), filter('Errors', true),
        h('button', { class: 'link', onclick: function(){ Actions.clearLog(s.id); } }, 'Clear'))),
    h('ul', { class: 'log', 'data-log': s.id }));
}

// Re-render just the request lists.
function renderLogs(){
  S.servers.forEach(function(s){
    var ul = document.querySelector('ul[data-log="' + s.id + '"]');
    if (!ul) return;
    var rows = s.errorsOnly ? s.log.filter(function(r){ return r.status >= 400 || r.method === 'WARN'; }) : s.log;
    if (!rows.length) { ul.replaceChildren(h('li', { class: 'meta', text: s.errorsOnly ? 'No errors.' : 'No requests yet.' })); return; }
    ul.replaceChildren.apply(ul, rows.slice(0, 30).map(function(r){
      var cls = r.status >= 500 ? 'bad' : r.status >= 400 || !r.status ? 'warn' : r.status >= 300 ? 'mid' : 'ok';
      var key = r.time + ' ' + r.path;
      return h('li', { class: 'req' },
        h('button', { class: 'reqbtn', 'aria-expanded': String(s.openRow === key), onclick: function(){ Actions.openRow(s.id, key); } },
          h('span', { class: 'code ' + cls, text: r.status ? String(r.status) : '!' }),
          h('span', { class: 'method', text: r.method }),
          h('span', { class: 'path', text: r.path }),
          h('span', { class: 'ms', text: r.ms + ' ms' })),
        s.openRow === key ? h('div', { class: 'detail', text:
          r.path + '\nFrom ' + (r.remote || '?') + ' at ' + new Date(r.time).toLocaleTimeString() + ', ' + formatBytes(r.bytes) }) : null);
    }));
  });
}
