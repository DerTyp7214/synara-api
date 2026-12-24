import { html, useState, useEffect } from '../vendor/preact-htm.js';

const AUTH_COOKIE = 'synara-auth';
const REFRESH_COOKIE = 'synara-refresh';

let refreshing = null;

function getCookie(name) {
    const parts = `; ${document.cookie}`.split(`; ${name}=`);
    return parts.length === 2 ? parts.pop().split(';').shift() : null;
}

function storeTokens(data) {
    const secure = location.protocol === 'https:' ? '; Secure' : '';
    const expires = new Date(data.expiresAt).toUTCString();
    document.cookie = `${AUTH_COOKIE}=${data.token}; path=/; expires=${expires}; SameSite=Strict${secure}`;
    document.cookie = `${REFRESH_COOKIE}=${data.refreshToken}; path=/; max-age=2592000; SameSite=Strict${secure}`;
}

export function clearTokens() {
    document.cookie = `${AUTH_COOKIE}=; path=/; expires=Thu, 01 Jan 1970 00:00:00 GMT`;
    document.cookie = `${REFRESH_COOKIE}=; path=/; expires=Thu, 01 Jan 1970 00:00:00 GMT`;
}

async function tryTokenRefresh() {
    const refreshToken = getCookie(REFRESH_COOKIE);
    if (!refreshToken) return false;
    try {
        const res = await fetch('/refresh-token', {
            method: 'POST',
            headers: { 'Content-Type': 'application/json' },
            body: JSON.stringify({ refreshToken }),
        });
        if (!res.ok) return false;
        storeTokens(await res.json());
        return true;
    } catch (e) {
        return false;
    }
}

function renewTokens(rejectedToken) {
    const current = getCookie(AUTH_COOKIE);
    if (current && current !== rejectedToken) return Promise.resolve(true);
    refreshing ??= tryTokenRefresh().finally(() => {
        refreshing = null;
    });
    return refreshing;
}

export async function apiFetch(url, options = {}) {
    const token = getCookie(AUTH_COOKIE);
    let res = await fetch(url, { credentials: 'same-origin', ...options });
    if (res.status === 401 && await renewTokens(token)) {
        res = await fetch(url, { credentials: 'same-origin', ...options });
    }
    return res;
}

export async function errorText(res) {
    const text = (await res.text().catch(() => '')).trim();
    if (text.startsWith('"')) {
        try {
            return JSON.parse(text);
        } catch (e) {
            return text;
        }
    }
    return text || `${res.status} ${res.statusText}`;
}

export class HttpError extends Error {
    constructor(status, message) {
        super(message);
        this.status = status;
    }
}

export async function apiJson(url, options) {
    const res = await apiFetch(url, options);
    if (!res.ok) throw new HttpError(res.status, await errorText(res));
    const text = await res.text();
    return text ? JSON.parse(text) : null;
}

export async function checkSession() {
    if (!getCookie(AUTH_COOKIE) && !getCookie(REFRESH_COOKIE)) return { notice: null };
    try {
        const res = await apiFetch('/userInfo');
        if (res.status === 401) {
            clearTokens();
            return { notice: 'Your session has expired. Sign in again.' };
        }
        if (!res.ok) return { notice: await errorText(res) };
        const info = await res.json();
        if (!info.isAdmin) {
            clearTokens();
            return { notice: `The account "${info.username}" is not an administrator. Sign in with an administrator account.` };
        }
        return { user: info };
    } catch (e) {
        return { notice: `The server could not be reached: ${e.message}` };
    }
}

export function Login({ notice, onLoggedIn }) {
    const [username, setUsername] = useState('');
    const [password, setPassword] = useState('');
    const [error, setError] = useState(notice);
    const [busy, setBusy] = useState(false);

    useEffect(() => setError(notice), [notice]);

    const submit = async e => {
        e.preventDefault();
        setBusy(true);
        setError(null);
        try {
            const res = await fetch('/authenticate', {
                method: 'POST',
                headers: { 'Content-Type': 'application/json' },
                body: JSON.stringify({ username, password }),
            });
            if (res.status === 429) {
                const wait = res.headers.get('Retry-After');
                throw new Error(wait ? `Too many failed attempts. Try again in ${wait} s.` : 'Too many failed attempts. Try again later.');
            }
            if (res.status === 401) throw new Error('Wrong username or password.');
            if (!res.ok) throw new Error(await errorText(res));
            storeTokens(await res.json());
            const result = await checkSession();
            if (result.user) {
                setPassword('');
                onLoggedIn(result.user);
            } else {
                setError(result.notice);
            }
        } catch (err) {
            setError(err.message || 'Sign-in failed.');
        } finally {
            setBusy(false);
        }
    };

    return html`
        <div class="login-wrap">
            <form class="card login" onSubmit=${submit} aria-labelledby="login-title">
                <h1 id="login-title">Synara admin</h1>
                <p class="muted">Sign in with an administrator account to manage this server.</p>
                <label class="field">Username
                    <input type="text" autocomplete="username" required value=${username}
                        onInput=${e => setUsername(e.currentTarget.value)} />
                </label>
                <label class="field">Password
                    <input type="password" autocomplete="current-password" required value=${password}
                        onInput=${e => setPassword(e.currentTarget.value)} />
                </label>
                ${error && html`<div class="errbox" role="alert">${error}</div>`}
                <button class="btn primary" type="submit" disabled=${busy}>${busy ? 'Signing in…' : 'Sign in'}</button>
            </form>
        </div>`;
}
