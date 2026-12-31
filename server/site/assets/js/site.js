/* 妍宇远程 · 官网交互
   - 移动导航（aria-expanded / Esc / 点外关闭 / 点击链接关闭 / 视口变宽关闭）
   - 头部滚动阴影
   - 进入视口的轻微揭示动效（尊重 prefers-reduced-motion）
   - 下载卡片：读取 /api/v1/update/latest?platform=...&version=0.0.0，失败时使用内置最新版本
*/
(function () {
  'use strict';

  var reduceMotion = !!(window.matchMedia && window.matchMedia('(prefers-reduced-motion: reduce)').matches);

  /* ------------------------------------------------------------ header + mobile nav */
  var header = document.querySelector('.site-header');
  var toggle = document.querySelector('.menu-toggle');
  var nav = document.getElementById('site-nav');

  function setMenu(open) {
    if (!toggle || !nav) return;
    toggle.setAttribute('aria-expanded', open ? 'true' : 'false');
    toggle.setAttribute('aria-label', open ? '关闭导航菜单' : '打开导航菜单');
    nav.classList.toggle('is-open', open);
    document.body.classList.toggle('nav-open', open);
  }

  if (toggle && nav) {
    toggle.addEventListener('click', function () {
      setMenu(toggle.getAttribute('aria-expanded') !== 'true');
    });

    nav.addEventListener('click', function (event) {
      if (event.target.closest('a')) setMenu(false);
    });

    document.addEventListener('keydown', function (event) {
      if (event.key === 'Escape' && toggle.getAttribute('aria-expanded') === 'true') {
        setMenu(false);
        toggle.focus();
      }
    });

    document.addEventListener('click', function (event) {
      if (toggle.getAttribute('aria-expanded') !== 'true') return;
      if (nav.contains(event.target) || toggle.contains(event.target)) return;
      setMenu(false);
    });

    window.addEventListener('resize', function () {
      if (window.innerWidth > 960) setMenu(false);
    });
  }

  if (header) {
    var updateHeader = function () {
      header.classList.toggle('is-scrolled', window.scrollY > 8);
    };
    updateHeader();
    window.addEventListener('scroll', updateHeader, { passive: true });
  }

  /* ------------------------------------------------------------ reveal on scroll */
  var revealEls = Array.prototype.slice.call(document.querySelectorAll('.reveal'));
  if (revealEls.length) {
    if ('IntersectionObserver' in window && !reduceMotion) {
      var observer = new IntersectionObserver(function (entries) {
        entries.forEach(function (entry) {
          if (entry.isIntersecting) {
            entry.target.classList.add('is-inview');
            observer.unobserve(entry.target);
          }
        });
      }, { rootMargin: '0px 0px -8% 0px', threshold: 0.06 });
      revealEls.forEach(function (el) {
        el.classList.add('will-reveal');
        observer.observe(el);
      });
    } else {
      revealEls.forEach(function (el) { el.classList.add('is-inview'); });
    }
  }

  /* ------------------------------------------------------------ download cards */
  var UPDATE_ENDPOINT = '/api/v1/update/latest';
  var FALLBACK = {
    windows: {
      version: '1.7.38',
      size: 47929344,
      publishedAt: '2026-12-30T20:53:31+08:00',
      downloadUrl: 'https://remote.example.com/signal/download/YanYuRemote-Setup-1.7.38.exe',
      notes: 'Windows 10/11 64 位安装程序。'
    },
    android: {
      version: '1.5.85',
      size: 32899186,
      publishedAt: '2026-12-31T03:41:16+08:00',
      downloadUrl: 'https://remote.example.com/releases/android/YanYuRemote-Android-1.5.85.apk',
      notes: 'Android 8.0 及以上控制端。'
    }
  };

  function setField(card, field, text) {
    var el = card.querySelector('[data-field="' + field + '"]');
    if (el) el.textContent = text;
  }

  function formatBytes(value) {
    var bytes = Number(value);
    if (!isFinite(bytes) || bytes <= 0) return '';
    var units = ['B', 'KB', 'MB', 'GB'];
    var index = Math.min(units.length - 1, Math.floor(Math.log(bytes) / Math.log(1024)));
    var amount = bytes / Math.pow(1024, index);
    var digits = index === 0 ? 0 : (amount >= 10 ? 1 : 2);
    return amount.toFixed(digits) + ' ' + units[index];
  }

  function formatDate(value) {
    if (!value) return '';
    var date = new Date(value);
    if (isNaN(date.getTime())) return '';
    function pad(n) { return n < 10 ? '0' + n : String(n); }
    return date.getFullYear() + '-' + pad(date.getMonth() + 1) + '-' + pad(date.getDate());
  }

  function formatVersion(value) {
    var clean = String(value == null ? '' : value).trim();
    if (!clean) return '';
    return /^v/i.test(clean) ? clean : 'v' + clean;
  }

  function safeDownloadUrl(value) {
    if (typeof value !== 'string' || !value.trim()) return '';
    try {
      var url = new URL(value, window.location.origin);
      if (url.protocol !== 'https:' && url.protocol !== 'http:') return '';
      return url.href;
    } catch (err) {
      return '';
    }
  }

  function renderCard(card, data, state) {
    var platform = card.getAttribute('data-platform');
    var fallback = FALLBACK[platform] || {};
    var source = data && typeof data === 'object' ? data : {};

    var version = String(source.version == null ? '' : source.version).trim() || String(fallback.version || '');
    var size = (source.size != null && isFinite(Number(source.size)) && Number(source.size) > 0) ? source.size : fallback.size;
    var date = formatDate(source.publishedAt) || formatDate(fallback.publishedAt);
    var notes = (typeof source.notes === 'string' && source.notes.trim()) ? source.notes.trim() : (fallback.notes || '');

    var url = '';
    if (platform === 'windows') {
      url = 'https://remote.example.com/signal/download/YanYuRemote-Setup-' + encodeURIComponent(version.replace(/^v/i, '')) + '.exe';
    } else if (platform === 'android') {
      url = safeDownloadUrl(source.downloadUrl) || safeDownloadUrl(fallback.downloadUrl);
    }
    if (!url) return;

    setField(card, 'version', formatVersion(version));
    setField(card, 'size', formatBytes(size) || '—');
    setField(card, 'date', date || '—');

    var notesEl = card.querySelector('[data-field="notes"]');
    if (notesEl) {
      notesEl.textContent = notes;
      var notesWrap = notesEl.closest ? notesEl.closest('.dl-notes') : null;
      if (notesWrap) notesWrap.hidden = !notes;
      else notesEl.hidden = !notes;
    }

    var links = card.querySelectorAll('[data-download]');
    for (var i = 0; i < links.length; i += 1) {
      links[i].setAttribute('href', url);
    }

    if (state) card.setAttribute('data-state', state);
  }

  function requestPlatform(card, platform) {
    if (typeof window.fetch !== 'function') {
      renderCard(card, FALLBACK[platform] || {}, 'fallback');
      card.removeAttribute('aria-busy');
      return;
    }

    var controller = (typeof AbortController === 'function') ? new AbortController() : null;
    var timer = window.setTimeout(function () { if (controller) controller.abort(); }, 7000);
    var requestUrl = UPDATE_ENDPOINT + '?platform=' + encodeURIComponent(platform) + '&version=0.0.0';
    var options = {
      method: 'GET',
      mode: 'same-origin',
      credentials: 'same-origin',
      cache: 'no-store',
      headers: { 'Accept': 'application/json' }
    };
    if (controller) options.signal = controller.signal;

    fetch(requestUrl, options).then(function (response) {
      if (!response.ok) throw new Error('HTTP ' + response.status);
      return response.json();
    }).then(function (data) {
      if (!data || typeof data !== 'object' || !data.version) throw new Error('Missing version');
      if (data.hasUpdate === false) throw new Error('No published release');
      if (platform === 'android' && !safeDownloadUrl(data.downloadUrl)) throw new Error('Missing downloadUrl');
      renderCard(card, data, 'live');
      if (typeof data.sha256 === 'string' && data.sha256.trim()) {
        card.setAttribute('data-sha256', data.sha256.trim());
      }
    }).catch(function () {
      renderCard(card, FALLBACK[platform] || {}, 'fallback');
    }).then(function () {
      window.clearTimeout(timer);
      card.removeAttribute('aria-busy');
    });
  }

  var cards = document.querySelectorAll('.dl-card[data-platform]');
  for (var i = 0; i < cards.length; i += 1) {
    var card = cards[i];
    var platform = card.getAttribute('data-platform');
    if (!platform) continue;
    card.setAttribute('aria-busy', 'true');
    requestPlatform(card, platform);
  }
})();
