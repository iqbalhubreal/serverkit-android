/* Engine adapter: NATIVE (Android).
 * Same contract as 03-engine-web.js, but every call goes to Kotlin through the
 * ServerkitNative JavaScript interface (see ServerkitBridge.kt). */
"use strict";

var Engine = (function(){
  var pending = {};
  var seq = 0;
  var handlers = {};

  function call(method, payload){
    return new Promise(function(resolve, reject){
      var id = 'r' + (++seq);
      pending[id] = { resolve: resolve, reject: reject };
      try {
        ServerkitNative.call(id, method, JSON.stringify(payload || {}));
      } catch (e) {
        delete pending[id];
        reject(e);
      }
    });
  }

  // Kotlin answers every call through this function.
  window.__nativeResolve = function(id, env){
    var p = pending[id];
    if (!p) return;
    delete pending[id];
    if (env && env.ok) p.resolve(env.data);
    else p.reject(new Error((env && env.error) || 'Something went wrong'));
  };

  // Kotlin pushes events (requests, status changes) through this one.
  window.__nativeEvent = function(type, payload){
    (handlers[type] || []).slice().forEach(function(fn){
      try { fn(payload); } catch (e) { console.error(e); }
    });
  };

  return {
    mode: 'native',
    on: function(type, fn){ (handlers[type] = handlers[type] || []).push(fn); },

    init: function(){ return call('app.info'); },
    ready: function(){ call('app.ready').catch(function(){}); },

    addServer: function(){ return call('server.add'); },
    saveServer: function(cfg){ return call('server.save', cfg); },
    removeServer: function(id){ return call('server.remove', { id: id }); },
    pickFolder: function(id){ return call('server.pickFolder', { id: id }); },
    pickFiles: function(id){ return call('server.pickFiles', { id: id }); },
    importZip: function(id){ return call('server.importZip', { id: id }); },
    createTemplate: function(id, template){ return call('server.createTemplate', { id: id, template: template }); },
    clearRoot: function(id){ return call('server.clearRoot', { id: id }); },
    exportConfigs: function(){ return call('config.export'); },
    importConfigs: function(json){ return call('config.import', { json: json }); },
    startServer: function(id){ return call('server.start', { id: id }); },
    cancelStart: function(id){ return call('server.cancelStart', { id: id }); },
    stopServer: function(id){ return call('server.stop', { id: id }); },

    openBrowser: function(tabs, selectId){ return call('browser.open', { tabs: tabs, selectId: selectId }); },
    qr: function(text){ return call('qr.make', { text: text }); },
    copy: function(text){ return call('system.copy', { text: text }); },
    openExternal: function(url){ return call('system.open', { url: url }); }
  };
})();
