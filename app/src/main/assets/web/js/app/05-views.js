/* Views: everything is built with h(), so names and paths are always plain text */
"use strict";

function renderChrome(){
  var top = $('#top');
  var running = runningServers().length;
  top.replaceChildren(
    h('div', { class: 'brand' }, h('span', { class: 'brand-dot' }), 'Serverkit'),
    h('button', { class: 'btn small' + (running ? ' primary' : ''), disabled: !running, onclick: function(){ Actions.openBrowser(); } },
      icon('globe'), ' Browser' + (running ? ' (' + running + ')' : '')));
  var banner = $('#banner');
  if (Engine.mode === 'web') {
    banner.hidden = false;
    banner.textContent = 'Demo mode: servers are simulated. Install the Android app to really serve your files.';
  } else {
    banner.hidden = true;
  }
}

function renderMain(){
  renderChrome();
  var main = $('#main');
  var kids = S.servers.map(serverCard);
  if (!S.servers.length) {
    kids.push(h('section', { class: 'card center' },
      h('h2', null, 'No servers yet'),
      h('p', { class: 'muted' }, 'Add a server, pick a folder, import a ZIP, or start from a template. Add more servers to run several ports at once.')));
  }
  kids.push(h('button', { class: 'btn primary wide', onclick: Actions.addServer }, icon('plus'), ' Add server'));
  kids.push(h('div', { class: 'actions' },
    h('button', { class: 'btn ghost small', onclick: Actions.exportConfigs }, 'Export configs'),
    h('button', { class: 'btn ghost small', onclick: Actions.importConfigs }, 'Import configs')));
  main.replaceChildren(h('div', { class: 'stack' }, kids));
  renderLogs();
}

function switchRow(s, key, label, hint){
  var disabled = (key === 'lan' || key === 'autoPort' || key === 'python') && (s.running || s.starting);
  return h('label', { class: 'sw' + (disabled ? ' off' : '') },
    h('span', null, h('b', { text: label }), h('small', { text: hint })),
    h('input', { type: 'checkbox', role: 'switch', checked: s[key], disabled: disabled,
      onchange: function(e){ Actions.setFlag(s.id, key, e.target.checked); } }));
}

function serverCard(s){
  var locked = s.running || s.starting;
  var rootLabel = s.root ? s.root.name : 'Nothing selected';
  var rootMeta = !s.root ? 'Pick a folder, ZIP, or starter template' :
    s.root.type === 'files' ? 'Individual files' :
    s.root.type === 'local' ? 'App storage project' : 'Folder';

  var head = h('div', { class: 'card-head' },
    h('input', { class: 'title-input', type: 'text', value: s.name, maxlength: '40', 'aria-label': 'Server name',
      onchange: function(e){ Actions.setName(s.id, e.target.value); } }),
    h('span', { class: 'chip ' + (s.running ? 'on' : 'off'), text: s.running ? 'Running :' + s.actualPort : 'Stopped' }));

  var source = h('div', { class: 'source' },
    h('div', { class: 'badge' }, icon(s.root && s.root.type === 'files' ? 'file' : 'folder')),
    h('div', { class: 'grow' },
      h('div', { class: 'name', text: rootLabel }),
      h('div', { class: 'meta', text: rootMeta })),
    s.root && !locked ? h('button', { class: 'icon-btn', 'aria-label': 'Clear selection', onclick: function(){ Actions.clearRoot(s.id); } }, icon('trash')) : null);

  var pickers = h('div', { class: 'actions' },
    h('button', { class: 'btn', disabled: locked, onclick: function(){ Actions.pickFolder(s.id); } }, icon('folder'), ' Choose folder'),
    h('button', { class: 'btn ghost', disabled: locked, onclick: function(){ Actions.pickFiles(s.id); } }, icon('file'), ' Choose files'),
    h('button', { class: 'btn ghost', disabled: locked, onclick: function(){ Actions.importZip(s.id); } }, 'Import ZIP'));

  var templates = !locked ? h('div', { class: 'actions' },
    h('span', { class: 'meta', text: 'Templates:' }),
    h('button', { class: 'btn ghost small', onclick: function(){ Actions.createTemplate(s.id, 'html'); } }, 'HTML'),
    h('button', { class: 'btn ghost small', onclick: function(){ Actions.createTemplate(s.id, 'wasm'); } }, 'WASM'),
    h('button', { class: 'btn ghost small', onclick: function(){ Actions.createTemplate(s.id, 'flask'); } }, 'Flask')) : null;

  var portRow = h('div', { class: 'field' },
    h('label', { for: 'port-' + s.id, text: 'Port' }),
    h('input', { id: 'port-' + s.id, class: 'input port', type: 'number', inputmode: 'numeric', min: '1024', max: '65535',
      value: s.port, disabled: locked,
      oninput: function(e){ Actions.setPort(s.id, e.target.value); } }),
    h('span', { class: 'meta', text: '1024 to 65535' }));

  var options = h('div', { class: 'opts' },
    switchRow(s, 'python', 'Python backend (Flask / WSGI)', 'Runs app.py from the folder. Paths it does not handle still serve your files.'),
    switchRow(s, 'lan', 'Share on Wi-Fi', 'Let other devices on your network open it. Off = only this phone.'),
    switchRow(s, 'autoPort', 'Use next port if busy', 'Tries the following ports when this one is taken.'),
    switchRow(s, 'liveReload', 'Live reload', 'Pages reload when a file in the folder changes.'),
    switchRow(s, 'spa', 'Single-page app mode', 'Unknown paths return index.html.'),
    switchRow(s, 'cors', 'Allow cross-origin (CORS)', 'Adds CORS headers to every response.'),
    switchRow(s, 'coi', 'Cross-origin isolation (WASM)', 'Adds COOP/COEP headers for SharedArrayBuffer and multi-threaded WASM.'),
    switchRow(s, 'listing', 'Folder listings', 'Show a file list when a folder has no index.html.'));

  var optionsBlock = h('div', null,
    h('button', { class: 'link', 'aria-expanded': s.expanded ? 'true' : 'false', onclick: function(){ Actions.toggleExpanded(s.id); } },
      s.expanded ? 'Hide options' : 'Port and options'),
    s.expanded ? h('div', null, portRow, options) : null);

  var startBtn = h('button', { class: 'btn ' + (s.running ? 'danger' : 'primary'), disabled: s.starting, onclick: function(){ Actions.toggle(s.id); } },
    s.starting ? 'Starting…' : s.running ? 'Stop server' : 'Start server');
  var cancelBtn = s.starting ? h('button', { class: 'btn danger', onclick: function(){ Actions.cancelStart(s.id); } }, 'Cancel') : null;

  var footer = h('div', { class: 'actions' }, startBtn, cancelBtn,
    !locked ? h('button', { class: 'btn ghost', onclick: function(){ if (confirm('Remove "' + s.name + '"?')) Actions.removeServer(s.id); } }, 'Remove') : null);

  return h('section', { class: 'card', 'data-id': s.id },
    head, source, pickers, templates, optionsBlock, footer,
    s.error ? h('p', { class: 'error', role: 'alert', text: s.error }) : null,
    s.running ? runningBlock(s) : null);
}

function runningBlock(s){
  var lanUrl = null;
  s.urls.forEach(function(u){ if (!lanUrl && u.label !== 'This phone') lanUrl = u; });
  return h('div', { class: 'running' },
    h('div', { class: 'actions' },
      h('button', { class: 'btn primary', onclick: function(){ Actions.openBrowser(s.id); } }, icon('globe'), ' Open in app browser')),
    h('ul', { class: 'list' }, s.urls.map(function(u){
      return h('li', { class: 'urlrow' },
        h('div', { class: 'grow' }, h('div', { class: 'meta', text: u.label }), h('div', { class: 'url', text: u.url })),
        h('button', { class: 'icon-btn', 'aria-label': 'Copy ' + u.url, onclick: function(){ Actions.copy(u.url); } }, icon('copy')),
        h('button', { class: 'icon-btn', 'aria-label': 'Open ' + u.url + ' in Chrome', onclick: function(){ Actions.openExternal(u.url); } }, icon('ext')));
    })),
    !lanUrl ? h('p', { class: 'fine', text: 'Turn on "Share on Wi-Fi" (and restart) to open this from other devices.' }) :
      h('div', { class: 'qrbox' }, s.qr ? qrSvg(s.qr.size, s.qr.data) : null,
        h('p', { class: 'fine', text: 'Scan to open ' + lanUrl.url + ' on another device. Anyone on this network can see these files.' })),
    h('div', { class: 'card-head' }, h('h3', null, 'Requests'),
      h('button', { class: 'link', onclick: function(){ Actions.clearLog(s.id); } }, 'Clear')),
    h('ul', { class: 'log', 'data-log': s.id }));
}

// Re-render just the request lists.
function renderLogs(){
  S.servers.forEach(function(s){
    var ul = document.querySelector('ul[data-log="' + s.id + '"]');
    if (!ul) return;
    if (!s.log.length) { ul.replaceChildren(h('li', { class: 'meta', text: 'No requests yet.' })); return; }
    ul.replaceChildren.apply(ul, s.log.slice(0, 12).map(function(r){
      var cls = r.status >= 500 ? 'bad' : r.status >= 400 ? 'warn' : r.status >= 300 ? 'mid' : 'ok';
      return h('li', { class: 'req' },
        h('span', { class: 'code ' + cls, text: String(r.status) }),
        h('span', { class: 'method', text: r.method }),
        h('span', { class: 'path', text: r.path }),
        h('span', { class: 'ms', text: r.ms + ' ms' }));
    }));
  });
}
