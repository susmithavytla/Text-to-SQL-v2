'use strict';

// Authentication lives in an HttpOnly session cookie. Keep the CSRF token in memory only.
const workspace = (() => {
  let user, idleTimer;
  const signOut = document.getElementById('logout');
  const channel = 'BroadcastChannel' in window ? new BroadcastChannel('textsql-session') : null;
  const openHome = value => location.replace(value.home === '/' ? '/' : '/ask.html');

  function leave() {
    document.body.hidden = true;
    location.replace('/login.html');
  }

  // Clear a visible balance on idle even if the browser makes no further requests.
  function resetIdleTimer() {
    clearTimeout(idleTimer);
    if (signOut && user?.idleSeconds > 0) {
      idleTimer = setTimeout(leave, user.idleSeconds * 1000 + 1000);
    }
  }

  async function read() {
    const response = await fetch('/api/session', {cache: 'no-store', signal: AbortSignal.timeout(15000)});
    if (!response.ok) throw new Error('Cannot check sign-in.');
    const current = await response.json();
    if (!current.csrfToken) throw new Error('Cannot verify session.');
    return current;
  }

  async function current() {
    const session = await read();
    if (signOut && (!session.authenticated || (user && user.username !== session.username))) {
      leave();
      throw new Error('Please sign in again.');
    }
    user = session;
    resetIdleTimer();
    return session;
  }

  async function request(path, options = {}) {
    const session = user || await current();
    const headers = new Headers(options.headers);
    if (options.method === 'POST') {
      headers.set('X-Requested-With', 'XMLHttpRequest');
      headers.set('X-CSRF-TOKEN', session.csrfToken);
    }
    const response = await fetch(path, {...options, headers, cache: 'no-store'});
    if (response.status === 401) leave();
    else if (response.ok) resetIdleTimer();
    if (response.status === 403) await current();
    return response;
  }

  if (signOut) {
    signOut.addEventListener('click', async () => {
      signOut.disabled = true;
      try {
        const response = await request('/logout', {method: 'POST'});
        if (!response.ok) throw new Error();
        channel?.postMessage('changed');
        leave();
      } catch {
        signOut.disabled = false;
        document.getElementById('sign-out-error').hidden = false;
      }
    });
    if (channel) channel.onmessage = leave;
    window.addEventListener('pagehide', () => { document.body.hidden = true; });
    // A restored tab must revalidate before it can display the prior user's data.
    document.addEventListener('visibilitychange', async () => {
      if (document.hidden) {
        document.documentElement.classList.add('locked');
      } else {
        try {
          await current();
          document.documentElement.classList.remove('locked');
        } catch { leave(); }
      }
    });
  }
  window.addEventListener('pageshow', event => {
    if (event.persisted) location.reload();
  });
  return {current, request, openHome, changed: () => channel?.postMessage('changed')};
})();
