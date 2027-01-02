/* Boot */
"use strict";

var _booted = false;

document.addEventListener('DOMContentLoaded', function(){
  if (_booted) return;   // never wire the engine twice
  _booted = true;
  wireEngine();
  Engine.init(true).then(function(info){
    S.servers = ((info && info.servers) || []).map(hydrate);
    S.servers.forEach(loadQr);
    ((info && info.autoStart) || []).forEach(function(id){ Actions.toggle(id); });
  }).catch(function(e){ toast((e && e.message) || 'Could not start'); }).then(function(){
    renderMain();
    if (Engine.ready) Engine.ready();
    // A script may still be running from before the screen was closed.
    Engine.scriptStatus(0).then(function(r){
      if (r && r.name) { S.script = { id: r.id, path: r.path, name: r.name, job: r.job }; changed(); }
    }).catch(function(){});
  });
});
