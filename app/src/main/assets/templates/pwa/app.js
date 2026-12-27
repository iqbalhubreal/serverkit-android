const status = document.getElementById('status');

// Service workers only run on localhost or HTTPS, so not from another device over plain Wi-Fi.
if ('serviceWorker' in navigator && window.isSecureContext) {
  navigator.serviceWorker.register('sw.js')
    .then(() => navigator.serviceWorker.ready)
    .then(() => { status.textContent = 'Ready to work offline ✓'; })
    .catch(err => { status.textContent = 'Service worker failed: ' + err.message; });
} else {
  status.textContent = 'Offline support needs localhost or HTTPS.';
}

const net = () => { document.getElementById('net').textContent = navigator.onLine ? 'Network: online' : 'Network: offline'; };
addEventListener('online', net);
addEventListener('offline', net);
net();
