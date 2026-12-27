(function () {
  var root = document.documentElement;
  var meta = document.getElementById('metaTheme');
  var KEY = 'flint-site-theme';

  function apply(theme) {
    root.setAttribute('data-theme', theme);
    if (meta) meta.setAttribute('content', theme === 'dark' ? '#151517' : '#ffffff');
  }
  function stored() {
    try { return localStorage.getItem(KEY); } catch (e) { return null; }
  }

  var mq = window.matchMedia ? window.matchMedia('(prefers-color-scheme: dark)') : null;
  var saved = stored();
  apply(saved || (mq && !mq.matches ? 'light' : 'dark'));

  var btn = document.getElementById('themeToggle');
  if (btn) {
    btn.addEventListener('click', function () {
      var next = root.getAttribute('data-theme') === 'dark' ? 'light' : 'dark';
      apply(next);
      try { localStorage.setItem(KEY, next); } catch (e) {}
    });
  }
  if (mq && mq.addEventListener) {
    mq.addEventListener('change', function (e) {
      if (!stored()) apply(e.matches ? 'dark' : 'light');
    });
  }

  var year = document.getElementById('year');
  if (year) year.textContent = String(new Date().getFullYear());

  // 滚动出现动画
  var els = document.querySelectorAll('.reveal');
  if ('IntersectionObserver' in window) {
    var io = new IntersectionObserver(function (entries) {
      entries.forEach(function (en) {
        if (en.isIntersecting) {
          en.target.classList.add('in');
          io.unobserve(en.target);
        }
      });
    }, { threshold: 0.1, rootMargin: '0px 0px -40px 0px' });
    Array.prototype.forEach.call(els, function (el) { io.observe(el); });
  } else {
    Array.prototype.forEach.call(els, function (el) { el.classList.add('in'); });
  }

  // 读取最新 release（含 beta）：更新版本号、APK 大小与下载链接；失败保留页面静态文案
  fetch('https://api.github.com/repos/Copfire-Studio/Flint-agent/releases?per_page=5', {
    headers: { Accept: 'application/vnd.github+json' }
  }).then(function (r) {
    if (!r.ok) throw new Error('http ' + r.status);
    return r.json();
  }).then(function (list) {
    var rel = null;
    (Array.isArray(list) ? list : []).forEach(function (r) {
      if (!rel && r && r.tag_name && !r.draft) rel = r;
    });
    if (!rel) return;
    var tag = rel.tag_name;
    var apk = null;
    (rel.assets || []).forEach(function (a) {
      if (!apk && a.name && /\.apk$/i.test(a.name)) apk = a;
    });
    var ver = document.getElementById('verText');
    if (ver) ver.textContent = tag;
    var dv = document.getElementById('dlVer');
    if (dv) dv.textContent = tag;
    var url = (apk && apk.browser_download_url) || 'https://github.com/Copfire-Studio/Flint-agent/releases/latest';
    ['dlTop', 'dlBtn', 'dlBtn2'].forEach(function (id) {
      var a = document.getElementById(id);
      if (a) a.href = url;
    });
    if (apk && apk.size) {
      var ds = document.getElementById('dlSize');
      if (ds) ds.textContent = '约 ' + (apk.size / 1048576).toFixed(1) + ' MB';
    }
  }).catch(function () {});
})();
