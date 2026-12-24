/* Controller: user actions + engine events -> state */
"use strict";

var Actions = {
  // ---- list ----
  addServer: function(){
    Engine.addServer().then(function(cfg){
      var s = hydrate(cfg);
      s.expanded = true;
      S.servers.push(s);
      changed();
    }).catch(function(e){ toast(e.message || 'Could not add a server'); });
  },
  removeServer: function(id){
    var s = serverById(id); if (!s) return;
    var stop = s.running ? Engine.stopServer(id) : Promise.resolve();
    stop.then(function(){ return Engine.removeServer(id); }).then(function(){
      S.servers = S.servers.filter(function(x){ return x.id !== id; });
      changed();
    }).catch(function(e){ toast(e.message || 'Could not remove'); });
  },
  toggleExpanded: function(id){
    var s = serverById(id); if (!s) return;
    s.expanded = !s.expanded; changed();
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
  pickFolder: function(id){
    Engine.pickFolder(id).then(function(r){ applyRoot(id, r); }).catch(function(e){ toast(e.message || 'Could not open the folder'); });
  },
  pickFiles: function(id){
    Engine.pickFiles(id).then(function(r){ applyRoot(id, r); }).catch(function(e){ toast(e.message || 'Could not open the files'); });
  },
  importZip: function(id){
    if (!Engine.importZip) { toast('ZIP import requires the Android app.'); return; }
    Engine.importZip(id).then(function(r){
      applyRoot(id, r);
      if (r && r.root) toast('Imported ' + r.root.name);
    }).catch(function(e){ toast(e.message || 'Could not import ZIP'); });
  },
  createTemplate: function(id, tpl){
    if (!Engine.createTemplate) { toast('Templates require the Android app.'); return; }
    Engine.createTemplate(id, tpl).then(function(r){
      var s = serverById(id);
      if (s && r && r.root) {
        s.root = r.root;
        if (r.python) s.python = true;
        s.error = '';
        changed();
        toast('Created ' + r.root.name);
      }
    }).catch(function(e){ toast(e.message || 'Could not create template'); });
  },
  clearRoot: function(id){
    Engine.clearRoot(id).then(function(){ var s = serverById(id); if (s) { s.root = null; changed(); } }).catch(noop);
  },
  exportConfigs: function(){
    if (!Engine.exportConfigs) { toast('Config export requires the Android app.'); return; }
    Engine.exportConfigs().then(function(r){
      return Engine.copy(r.json || '[]').then(function(){ toast('Server configs copied as JSON'); });
    }).catch(function(e){ toast(e.message || 'Could not export configs'); });
  },
  importConfigs: function(){
    if (!Engine.importConfigs) { toast('Config import requires the Android app.'); return; }
    var raw = prompt('Paste exported Serverkit config JSON:');
    if (!raw || !raw.trim()) return;
    Engine.importConfigs(raw).then(function(r){
      S.servers = (r.servers || []).map(hydrate);
      changed();
      toast('Imported ' + (r.count || 0) + ' server(s)');
    }).catch(function(e){ toast(e.message || 'Invalid config JSON'); });
  },

  // ---- start / stop ----
  toggle: function(id){
    var s = serverById(id); if (!s || s.starting) return;
    if (s.running) {
      Engine.stopServer(id).then(function(){ markStopped(id); }).catch(function(e){ toast(e.message || 'Could not stop'); });
      return;
    }
    var err = validate(s);
    if (err) { s.error = err; changed(); return; }
    s.error = ''; s.starting = true; changed();
    Engine.startServer(id).then(function(r){
      s.starting = false; s.running = true; s.actualPort = r.port; s.urls = r.urls || [];
      if (r.port !== s.port) toast('Port ' + s.port + ' was busy, using ' + r.port + '.');
      s.qr = null;
      changed();
      loadQr(s);
    }).catch(function(e){
      s.starting = false; s.running = false; s.error = e.message || 'Could not start the server';
      changed();
    });
  },
  cancelStart: function(id){
    var s = serverById(id); if (!s || !s.starting) return;
    s.error = ''; changed();
    Engine.cancelStart(id).then(function(){
      s.starting = false;
      s.running = false;
      s.error = 'Server start cancelled.';
      changed();
    }).catch(function(e){ toast(e.message || 'Could not cancel server start'); });
  },

  // ---- opening ----
  openBrowser: function(selectId){
    var tabs = runningServers().map(function(s){
      return { id: s.id, title: s.name + ' :' + s.actualPort, url: s.urls[0] ? s.urls[0].url : 'http://localhost:' + s.actualPort + '/' };
    });
    if (!tabs.length) { toast('Start a server first.'); return; }
    Engine.openBrowser(tabs, selectId || tabs[0].id).catch(function(e){ toast(e.message || 'Could not open the browser'); });
  },
  openExternal: function(url){ Engine.openExternal(url).catch(function(e){ toast(e.message || 'Could not open the link'); }); },
  copy: function(url){
    Engine.copy(url).then(function(){ toast('Copied'); }).catch(function(e){ toast(e.message || 'Could not copy'); });
  },
  clearLog: function(id){ var s = serverById(id); if (s) { s.log = []; logChanged(); } }
};

function hydrate(cfg){
  var s = Object.assign({ running: false, actualPort: 0, urls: [], starting: false, error: '', log: [], expanded: false, qr: null, coi: false }, cfg);
  if (s.running && !s.actualPort) s.actualPort = s.port;
  return s;
}

function persist(s){
  Engine.saveServer({ id: s.id, name: s.name, port: s.port, lan: s.lan, autoPort: s.autoPort, python: s.python,
                      cors: s.cors, spa: s.spa, liveReload: s.liveReload, listing: s.listing, coi: !!s.coi }).catch(noop);
}

function applyRoot(id, r){
  var s = serverById(id);
  if (s && r && r.root) { s.root = r.root; s.error = ''; changed(); }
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

function loadQr(s){
  var lan = null;
  (s.urls || []).forEach(function(u){ if (!lan && u.label !== 'This phone') lan = u.url; });
  if (!lan) return;
  Engine.qr(lan).then(function(q){ s.qr = { size: q.size, data: q.data }; changed(); }).catch(noop);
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
    if (s.log.length > 60) s.log.length = 60;
    logChanged();
  });
  Engine.on('error', function(p){ toast(p && p.message ? p.message : 'Something went wrong'); });
}
