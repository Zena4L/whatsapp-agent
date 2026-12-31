// Seller console behaviour. Loaded as a file so the Content-Security-Policy can forbid inline scripts.
(function () {
  // Send the CSRF token with every htmx request.
  document.addEventListener('htmx:configRequest', function (e) {
    var token = document.querySelector('meta[name="_csrf"]');
    var header = document.querySelector('meta[name="_csrf_header"]');
    if (token && header) e.detail.headers[header.content] = token.content;
  });

  // Keep the newest message in view, unless the seller scrolled up to read (the inbox polls every 10 s).
  var stick = true;
  document.addEventListener('scroll', function (e) {
    if (e.target && e.target.id === 'chat-log') stick = e.target.scrollHeight - e.target.scrollTop - e.target.clientHeight < 60;
  }, true);
  function scrollChat() {
    var log = document.getElementById('chat-log');
    if (log && stick) log.scrollTop = log.scrollHeight;
  }

  // Test chat: show the customer's message at once, clear the box, keep the newest message in view.
  document.addEventListener('htmx:beforeRequest', function (e) {
    var form = e.target.closest && e.target.closest('[data-chat-send]');
    if (!form) return;
    var input = form.querySelector('input[name="text"]');
    var text = input ? input.value.trim() : (form.dataset.label || '');
    if (!text) { e.preventDefault(); return; }
    var bubble = document.createElement('div');
    bubble.className = 'bubble customer pending';
    bubble.textContent = text;
    var log = document.getElementById('chat-log');
    var typing = document.getElementById('typing');
    log.insertBefore(bubble, typing);
    if (input) input.value = '';
    document.querySelectorAll('.quick button').forEach(function (b) { b.disabled = true; });
    stick = true;
    scrollChat();
  });
  document.addEventListener('htmx:afterRequest', function (e) {
    if (!(e.target.closest && e.target.closest('[data-chat-send]'))) return;
    document.querySelectorAll('.bubble.pending').forEach(function (b) { b.remove(); });
    var input = document.querySelector('[data-chat-send] input[name="text"]');
    if (input) input.focus();
  });
  document.addEventListener('htmx:afterSettle', scrollChat);
  document.addEventListener('DOMContentLoaded', scrollChat);

  // Ask before destructive buttons marked data-confirm.
  document.addEventListener('submit', function (e) {
    var msg = e.target.getAttribute && e.target.getAttribute('data-confirm');
    if (msg && !window.confirm(msg)) e.preventDefault();
  });
})();
