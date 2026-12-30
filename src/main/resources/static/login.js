'use strict';

const form = document.getElementById('login');
const password = document.getElementById('password');
const submit = document.getElementById('sign-in');
const reveal = document.getElementById('reveal');
const errorMessage = document.getElementById('login-error');

function showPassword(show) {
  password.type = show ? 'text' : 'password';
  reveal.setAttribute('aria-label', show ? 'Hide password' : 'Show password');
}
reveal.addEventListener('click', () => showPassword(password.type === 'password'));

async function start() {
  try {
    const session = await workspace.current();
    if (session.authenticated) return workspace.openHome(session);
  } catch {
    errorMessage.textContent = 'Unable to reach the server. Check your connection and try again.';
  }
  submit.disabled = false;
}

form.addEventListener('submit', async event => {
  event.preventDefault();
  if (submit.disabled) return;
  errorMessage.textContent = '';
  submit.disabled = true;
  submit.querySelector('span').textContent = 'Signing in…';
  showPassword(false);
  try {
    // Refresh after an expired sign-in page or a session change in another tab.
    const current = await workspace.current();
    if (current.authenticated) return workspace.openHome(current);
    const body = new URLSearchParams(new FormData(form));
    body.set('username', body.get('username').trim());
    const response = await fetch('/login', {
      method: 'POST', cache: 'no-store', body,
      headers: {'X-CSRF-TOKEN': current.csrfToken, 'X-Requested-With': 'XMLHttpRequest'}
    });
    if (response.status === 401) {
      errorMessage.textContent = 'Incorrect username or password. Please try again.';
    } else if (response.status === 503) {
      errorMessage.textContent = 'Sign-in is temporarily unavailable. Please try again later.';
    } else if (response.status === 403) {
      errorMessage.textContent = 'Your sign-in page expired. Please try again.';
    } else {
      if (!response.ok) throw new Error();
      const session = await workspace.current();
      if (!session.authenticated) throw new Error();
      workspace.changed();
      workspace.openHome(session);
      return;
    }
  } catch {
    errorMessage.textContent = 'Could not sign in. Check your connection and try again.';
  } finally {
    password.value = '';
    if (errorMessage.textContent) {
      submit.disabled = false;
      submit.querySelector('span').textContent = 'Sign in';
      password.focus();
    }
  }
});
start();
