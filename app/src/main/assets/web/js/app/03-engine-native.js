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

    init: function(boot){ return call('app.info', { boot: !!boot }); },
    ready: function(){ call('app.ready').catch(function(){}); },

    addServer: function(){ return call('server.add'); },
    saveServer: function(cfg){ return call('server.save', cfg); },
    removeServer: function(id){ return call('server.remove', { id: id }); },
    pickFolder: function(id){ return call('server.pickFolder', { id: id }); },
    pickFiles: function(id){ return call('server.pickFiles', { id: id }); },
    importZip: function(id){ return call('server.importZip', { id: id }); },
    clearRoot: function(id){ return call('server.clearRoot', { id: id }); },
    listFiles: function(id, path){ return call('project.list', { id: id, path: path }); },
    readFile: function(id, path){ return call('project.read', { id: id, path: path }); },
    writeFile: function(id, path, text){ return call('project.write', { id: id, path: path, text: text }); },
    deleteFile: function(id, path){ return call('project.delete', { id: id, path: path }); },
    scriptStart: function(id, path, args){ return call('script.start', { id: id, path: path, args: args }); },
    scriptStatus: function(from){ return call('script.status', { from: from }); },
    scriptInput: function(text){ return call('script.input', { text: text }); },
    scriptStop: function(){ return call('script.stop'); },
    pipList: function(){ return call('pip.list'); },
    pipInstall: function(spec){ return call('pip.install', { spec: spec }); },
    pipRemove: function(name){ return call('pip.remove', { name: name }); },
    listFolders: function(id){ return call('project.folders', { id: id }); },
    previewFile: function(id, path){ return call('project.preview', { id: id, path: path }); },
    makeFolder: function(id, path){ return call('project.mkdir', { id: id, path: path }); },
    moveFile: function(id, path, to){ return call('project.move', { id: id, path: path, to: to }); },
    importFiles: function(id, path){ return call('project.import', { id: id, path: path }); },
    replaceFile: function(id, path){ return call('project.replace', { id: id, path: path }); },
    saveFile: function(id, path){ return call('project.saveFile', { id: id, path: path }); },
    exportProject: function(id){ return call('project.export', { id: id }); },
    clearLog: function(id){ return call('server.clearLog', { id: id }); },
    pythonLogs: function(){ return call('python.logs'); },
    clearPythonLogs: function(){ return call('python.clearLogs'); },
    startServer: function(id){ return call('server.start', { id: id }); },
    cancelStart: function(id){ return call('server.cancelStart', { id: id }); },
    stopServer: function(id){ return call('server.stop', { id: id }); },

    openBrowser: function(tabs, selectId){ return call('browser.open', { tabs: tabs, selectId: selectId }); },
    qr: function(text){ return call('qr.make', { text: text }); },
    copy: function(text){ return call('system.copy', { text: text }); },
    openExternal: function(url){ return call('system.open', { url: url }); }
  };
})();
