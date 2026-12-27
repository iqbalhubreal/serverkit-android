/* Controller: user actions + engine events -> state */
"use strict";

var REPLACE_WARNING = 'This replaces the project saved for this server, including your edits. Continue?';

var Actions = {
  // ---- list ----
  addServer: function(){
    Engine.addServer().then(function(cfg){
      var s = hydrate(cfg);
      s.picking = true;
      S.servers.push(s);
      changed();
    }).catch(fail('Could not add a server'));
  },
  removeServer: function(id){
    var s = serverById(id); if (!s) return;
    var extra = s.hasProject ? ' Its saved project and app data are deleted.' : '';
    if (!confirm('Remove "' + s.name + '"?' + extra)) return;
    Engine.removeServer(id).then(function(){
      S.servers = S.servers.filter(function(x){ return x.id !== id; });
      changed();
    }).catch(fail('Could not remove'));
  },
  toggle_: function(id, key){
    var s = serverById(id); if (!s) return;
    s[key] = !s[key]; changed();
  },

  // ---- editing (inputs keep focus: no re-render on keystrokes) ----
  setName: function(id, v){
    var s = serverById(id); if (!s) return;
    s.name = String(v || '').replace(/\s+/g, ' ').trim().slice(0, 40) || 'Server';
    persist(s);
  },
  setPort: function(id, v){
    var s = serverById(id); if (!s) return;
    s.port = parseInt(v, 10) || 0;
    persist(s);
  },
  setFlag: function(id, key, value){
    var s = serverById(id); if (!s) return;
    s[key] = !!value;
    persist(s);
    changed();
  },

  // ---- choosing what to serve ----
  pickFolder: function(id){
    Engine.pickFolder(id).then(function(r){ applyRoot(id, r); }).catch(fail('Could not open the folder'));
  },
  pickFiles: function(id){
    Engine.pickFiles(id).then(function(r){ applyRoot(id, r); }).catch(fail('Could not open the files'));
  },
  importZip: function(id){
    var s = serverById(id); if (!s) return;
    if (s.hasProject && !confirm(REPLACE_WARNING)) return;
    Engine.importZip(id).then(function(r){ applyRoot(id, r); }).catch(fail('Could not import ZIP'));
  },
  createTemplate: function(id, tpl){
    var s = serverById(id); if (!s) return false;
    if (s.hasProject && !confirm(REPLACE_WARNING)) return false;
    Engine.createTemplate(id, tpl).then(function(r){ applyRoot(id, r); }).catch(fail('Could not create template'));
    return true;
  },
  clearRoot: function(id){
    Engine.clearRoot(id).then(function(){ var s = serverById(id); if (s) { s.root = null; changed(); } }).catch(fail('Could not clear'));
  },
  exportProject: function(id){
    Engine.exportProject(id).then(function(r){ if (r.saved) toast('Project saved'); }).catch(fail('Could not export'));
  },
  exportConfigs: function(){
    Engine.saveConfigs().then(function(r){ if (r.saved) toast('Server settings saved'); }).catch(fail('Could not export'));
  },
  importConfigs: function(){
    Engine.pickImport().then(function(r){
      if (r.count < 0) return;
      S.servers = (r.servers || []).map(hydrate);
      S.servers.forEach(loadQr);
      changed();
      toast('Imported ' + r.count + ' server(s)');
    }).catch(fail('Invalid config file'));
  },

  // ---- start / stop ----
  toggle: function(id){
    var s = serverById(id); if (!s || s.starting) return;
    if (s.running) {
      Engine.stopServer(id).then(function(){ markStopped(id); }).catch(fail('Could not stop'));
      return;
    }
    var err = validate(s);
    if (err) { s.error = err; changed(); return; }
    s.error = ''; s.starting = true; s.picking = false; changed();
    Engine.startServer(id).then(function(r){
      s.starting = false; s.running = true; s.actualPort = r.port; s.urls = r.urls || [];
      if (r.port !== s.port) toast('Port ' + s.port + ' was busy, using ' + r.port + '.');
      s.qr = null;
      changed();
      loadQr(s);
    }).catch(function(e){
      s.starting = false; s.running = false;
      var message = (e && e.message) || 'Could not start the server';
      if (/cancelled/i.test(message)) toast('Start cancelled');
      else s.error = message;
      changed();
    });
  },
  cancelStart: function(id){
    var s = serverById(id); if (!s || !s.starting) return;
    Engine.cancelStart(id).catch(fail('Could not cancel'));
  },

  // ---- opening ----
  openBrowser: function(selectId){
    var tabs = runningServers().map(function(s){
      return { id: s.id, title: s.name + ' :' + s.actualPort, url: 'http://localhost:' + s.actualPort + '/' };
    });
    if (!tabs.length) { toast('Start a server first.'); return; }
    Engine.openBrowser(tabs, selectId || tabs[0].id).catch(fail('Could not open the browser'));
  },
  openExternal: function(url){ Engine.openExternal(url).catch(fail('Could not open the link')); },
  copy: function(url){ Engine.copy(url).then(function(){ toast('Copied'); }).catch(fail('Could not copy')); },

  // ---- request log ----
  clearLog: function(id){
    var s = serverById(id); if (!s) return;
    s.log = []; logChanged();
    Engine.clearLog(id).catch(noop);
  },
  logFilter: function(id, errorsOnly){
    var s = serverById(id); if (!s) return;
    s.errorsOnly = errorsOnly; changed();
  },
  openRow: function(id, row){
    var s = serverById(id); if (!s) return;
    s.openRow = s.openRow === row ? null : row; logChanged();
  }
};

function hydrate(cfg){
  var s = Object.assign({ running: false, actualPort: 0, urls: [], starting: false, error: '', log: [], expanded: false,
                          picking: false, errorsOnly: false, openRow: null, qr: null }, cfg);
  if (s.running && !s.actualPort) s.actualPort = s.port;
  return s;
}

function persist(s){
  Engine.saveServer({ id: s.id, name: s.name, port: s.port, lan: s.lan, autoPort: s.autoPort, python: s.python,
                      cors: s.cors, spa: s.spa, liveReload: s.liveReload, listing: s.listing, coi: !!s.coi,
                      pinEnabled: s.pinEnabled, autoStart: s.autoStart }).catch(noop);
}

function applyRoot(id, r){
  var s = serverById(id);
  if (!s || !r || !r.root) return;
  if (r.python && !s.python) toast('app.py found: Python backend turned on');
  s.root = r.root;
  s.python = !!r.python;
  s.hasProject = !!r.hasProject;
  s.picking = false;
  s.error = '';
  changed();
}

function validate(s){
  if (!s.root) return 'Choose a folder or files to serve first.';
  if (!(s.port >= 1024 && s.port <= 65535)) return 'Port must be a number from 1024 to 65535.';
  return '';
}

function markStopped(id){
  var s = serverById(id); if (!s) return;
  s.running = false; s.starting = false; s.urls = []; s.qr = null;
  changed();
}

function lanAddress(s){
  for (var i = 0; i < (s.urls || []).length; i++) if (s.urls[i].label !== 'This phone') return s.urls[i].url;
  return null;
}

function loadQr(s){
  var lan = lanAddress(s);
  if (!lan) return;
  Engine.qr(lan).then(function(q){ s.qr = { size: q.size, data: q.data }; changed(); }).catch(noop);
}

// After coming back to the app: addresses, running state and requests may have changed.
function refresh(){
  Engine.init(false).then(function(info){
    (info.servers || []).forEach(function(cfg){
      var s = serverById(cfg.id);
      if (!s || s.starting) return;
      s.running = cfg.running; s.actualPort = cfg.actualPort || 0; s.urls = cfg.urls || [];
      s.log = cfg.log || [];
      s.qr = null;
      loadQr(s);
    });
    changed();
  }).catch(noop);
}

function wireEngine(){
  Engine.on('status', function(p){
    var s = serverById(p.id); if (!s) return;
    if (p.running) { s.running = true; s.actualPort = p.port; s.urls = p.urls || []; loadQr(s); changed(); }
    else markStopped(p.id);
  });
  Engine.on('request', function(r){
    var s = serverById(r.id); if (!s) return;
    s.log.unshift(r);
    if (s.log.length > 100) s.log.length = 100;
    logChanged();
  });
  Engine.on('resume', refresh);
  Engine.on('error', function(p){ toast(p && p.message ? p.message : 'Something went wrong'); });
}
