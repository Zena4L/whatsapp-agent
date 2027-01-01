// Landing page: the Twi / Pidgin / English switch in the hero demo. Without this script the Twi version shows.
document.addEventListener('DOMContentLoaded', function () {
  var buttons = document.querySelectorAll('.lang[data-lang]');
  buttons.forEach(function (button) {
    button.addEventListener('click', function () {
      var lang = button.getAttribute('data-lang');
      buttons.forEach(function (b) { b.setAttribute('aria-pressed', String(b === button)); });
      document.querySelectorAll('.demo [data-for]').forEach(function (el) {
        el.hidden = el.getAttribute('data-for') !== lang;
      });
    });
  });
});
