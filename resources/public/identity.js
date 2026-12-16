// Keep credentials in the server session; attach only page-bound CSRF/context values.
const csrf = document.querySelector('meta[name="csrf-token"]')?.content;
const context = document.querySelector('meta[name="tover-context"]')?.content;
const channel = typeof BroadcastChannel === 'function' ? new BroadcastChannel('tover-identity') : null;
const workspace = document.querySelector('meta[name="tover-workspace"]');
const left = sessionStorage.getItem('tover-workspace-left');
sessionStorage.removeItem('tover-workspace-left');

// This page belongs to an earlier selection or sign-in: load it again, and say so if the workspace differs.
function reloadChanged() {
  if (workspace) sessionStorage.setItem('tover-workspace-left', workspace.content);
  location.reload();
}

if (left && workspace && workspace.content !== left) {
  const translate = (key, parameters) => (window.toverTranslate ?? (k => k))(key, parameters);
  const notice = document.createElement('div');
  notice.id = 'bel-navigation-notice'; notice.className = 'navigation-notice';
  notice.setAttribute('role', 'alert');
  const dismiss = document.createElement('button');
  dismiss.type = 'button'; dismiss.textContent = translate('Dismiss');
  dismiss.addEventListener('click', () => notice.remove());
  notice.append(translate('The workspace was changed in another tab. “{workspace}” is open now. Unfinished input was not sent.',
    { workspace: workspace.dataset.name }), ' ', dismiss);
  document.body.append(notice);
}
channel?.addEventListener('message', reloadChanged);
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
    else if (response.status === 409 && response.headers.get('x-tover-error') === 'workspace-changed') reloadChanged();
    return response;
  };
}
