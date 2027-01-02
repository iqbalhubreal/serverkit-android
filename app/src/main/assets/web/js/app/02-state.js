/* Global UI state */
"use strict";

// Each server: {id, name, port, lan, autoPort, cors, spa, liveReload, listing, coi, python, pin, pinEnabled,
//               autoStart, hasProject, root:{type:'folder'|'files'|'local', name, count}|null,
//               running, actualPort, urls:[{label,url}], log:[]} plus view state (expanded, picking, ...)
var S = {
  servers: [],
  overlay: null,       // file browser, editor, script output or Python log; see 06-overlay.js
  script: null         // the last script that was run: {id, path, name, args}
};

function serverById(id){
  for (var i = 0; i < S.servers.length; i++) if (S.servers[i].id === id) return S.servers[i];
  return null;
}
function runningServers(){ return S.servers.filter(function(s){ return s.running; }); }

var _raf = 0, _logRaf = 0;
function changed(){
  if (_raf) return;
  _raf = requestAnimationFrame(function(){ _raf = 0; renderMain(); });
}
// Request rows arrive often; only refresh the log lists so inputs keep focus.
function logChanged(){
  if (_logRaf) return;
  _logRaf = requestAnimationFrame(function(){ _logRaf = 0; renderLogs(); });
}

function toast(msg){
  var t = $('#toast');
  if (!t) return;
  t.textContent = msg;
  t.hidden = false;
  clearTimeout(toast._t);
  toast._t = setTimeout(function(){ t.hidden = true; }, 3000);
}
function fail(fallback){
  return function(e){ toast((e && e.message) || fallback); };
}
