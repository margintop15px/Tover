// Keep credentials in the server session; attach only page-bound CSRF/context values.
const csrf = document.querySelector('meta[name="csrf-token"]')?.content;
const context = document.querySelector('meta[name="tover-context"]')?.content;
const channel = typeof BroadcastChannel === 'function' ? new BroadcastChannel('tover-identity') : null;
channel?.addEventListener('message', () => location.reload());
if (context && localStorage.getItem('tover-context') !== context) {
  localStorage.setItem('tover-context', context);
  channel?.postMessage('changed');
}

// Delegated, so a control that a patch replaced still works.
document.addEventListener('click', event => {
  const toggle = event.target.closest?.('.password-toggle');
  if (!toggle) return;
  const shown = toggle.getAttribute('aria-pressed') !== 'true';
  toggle.setAttribute('aria-pressed', String(shown));
  toggle.parentElement.querySelector('input').type = shown ? 'text' : 'password';
});

// A rate-limit answer counts down each second, then says the request may be repeated.
for (const element of document.querySelectorAll('[data-countdown]')) {
  let seconds = Number(element.dataset.countdown);
  const translate = (key, parameters) => (window.toverTranslate ?? (k => k))(key, parameters);
  const timer = setInterval(() => {
    seconds -= 1;
    element.textContent = seconds > 0
      ? translate('Too many requests. Try again in {seconds} seconds.', { seconds })
      : translate('You can try again now.');
    if (seconds <= 0) clearInterval(timer);
  }, 1000);
}

if (csrf) {
  const originalFetch = globalThis.fetch;
  globalThis.fetch = async (input, init) => {
    const url = new URL(input instanceof Request ? input.url : input, location.href);
    const headers = new Headers(init?.headers ?? (input instanceof Request ? input.headers : undefined));
    if (url.origin !== location.origin || !headers.has('Datastar-Request')) return originalFetch(input, init);
    headers.set('X-CSRF-Token', csrf);
    if (context) headers.set('X-Tover-Context', context);
    const response = await originalFetch(input, { ...init, headers });
    const language = response.headers.get('x-tover-language');
    if (language && language !== document.documentElement.lang) { location.reload(); return response; }
    const redirect = response.headers.get('x-tover-redirect');
    if (redirect) location.assign(redirect);
    else if (response.status === 401) location.assign('/auth/login');
    else if (response.status === 409 && response.headers.get('x-tover-error') === 'workspace-changed') location.reload();
    return response;
  };
}
