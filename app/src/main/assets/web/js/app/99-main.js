/* Boot */
"use strict";

var _booted = false;

document.addEventListener('DOMContentLoaded', function(){
  if (_booted) return;   // never wire the engine twice
  _booted = true;
  wireEngine();
  Engine.init().then(function(info){
    S.servers = ((info && info.servers) || []).map(hydrate);
    S.ips = (info && info.ips) || [];
    S.servers.forEach(loadQr);
  }).catch(function(e){ toast((e && e.message) || 'Could not start'); }).then(function(){
    renderMain();
    if (Engine.ready) Engine.ready();
  });
});
