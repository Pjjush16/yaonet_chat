// 壳缓存：页面走网络优先，断网时回落到上次的壳
// 离线资源：/lib 与 /models 下的推理内核、模型权重走 Cache API 持久化，等价于「装在应用内部目录」
const CACHE = 'yn-im-v49';
const ASR_CACHE = 'yn-asr-v1';
const ASR_PREFIX = ['/lib/', '/models/'];

self.addEventListener('install', (e) => {
  e.waitUntil(caches.open(CACHE).then((c) => c.addAll(['/'])));
  self.skipWaiting();
});
self.addEventListener('activate', (e) => {
  e.waitUntil(
    caches.keys().then((ks) => Promise.all(ks.filter((k) => k !== CACHE && k !== ASR_CACHE).map((k) => caches.delete(k))))
  );
  self.clients.claim();
});

function isAsrAsset(pathname) {
  return ASR_PREFIX.some((p) => pathname.startsWith(p));
}

self.addEventListener('fetch', (e) => {
  const url = new URL(e.request.url);
  if (e.request.method !== 'GET' || url.pathname.startsWith('/api') || url.pathname.startsWith('/ws')) return;

  // 模型与推理库：缓存优先，命中就直接返回，且永不被版本升级清掉
  if (isAsrAsset(url.pathname)) {
    e.respondWith(
      caches.open(ASR_CACHE).then((c) =>
        c.match(e.request).then((hit) => {
          if (hit) return hit;
          return fetch(e.request).then((res) => {
            if (res.ok) c.put(e.request, res.clone()).catch(() => {});
            return res;
          });
        })
      )
    );
    return;
  }

  // 导航请求必须绕过 HTTP 缓存，否则部署完用户还看着上一版 HTML
  const req = e.request.mode === 'navigate' ? new Request(e.request.url, { cache: 'reload', credentials: 'same-origin' }) : e.request;
  e.respondWith(
    fetch(req).then((res) => {
      const copy = res.clone();
      caches.open(CACHE).then((c) => c.put(e.request, copy)).catch(() => {});
      return res;
    }).catch(() => caches.match(e.request).then((r) => r || caches.match('/')))
  );
});
