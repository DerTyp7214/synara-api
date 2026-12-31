import { html, useState, useEffect } from '../vendor/preact-htm.js';
import {
    basePath, challengeOf, currentPage, isWebAddress, navigationTo, parseAnswer, randomToken, returnPage, screenFor, withoutAnswer,
} from './signin.js';

const AUTH_COOKIE = 'synara-auth';
const REFRESH_COOKIE = 'synara-refresh';
const SIGN_IN_KEY = 'synara-oidc';
const OPTIONS_TIMEOUT_MS = 10000;
const SSO_ADDRESS = 'Single sign-on only works at the addresses configured on the server (OIDC_PUBLIC_URL / OIDC_WEB_URLS). Open the admin page at one of them.';
const SSO_UNKNOWN = 'This sign-in was not started in this browser tab, or it has already been used. Start it again.';
const COOKIES_LOST = 'The browser did not keep the sign-in cookies. Allow cookies for this site and sign in again.';
const CONTINUE_SIGN_IN = 'Sign in to continue to the page you asked for.';

let refreshing = null;
let startup = null;
let requestedPage = null;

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

function leaveForRequestedPage() {
    const page = requestedPage;
    requestedPage = null;
    if (!page) return false;
    const target = `${basePath(location.pathname)}${page}`;
    const navigation = navigationTo(`${location.pathname}${location.search}${location.hash}`, target);
    if (navigation === 'stay') return false;
    location.replace(`${location.origin}${target}`);
    return navigation === 'load';
}

async function enterSession() {
    const result = await checkSession();
    if (!result.user) return { notice: result.notice ?? COOKIES_LOST };
    return leaveForRequestedPage() ? { leaving: true } : result;
}

function postJson(url, body) {
    return fetch(url, {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify(body),
    });
}

function throttled(res, what) {
    const wait = res.headers.get('Retry-After');
    return new Error(wait ? `Too many ${what}. Try again in ${wait} s.` : `Too many ${what}. Try again later.`);
}

function takePendingSignIn() {
    try {
        const stored = sessionStorage.getItem(SIGN_IN_KEY);
        sessionStorage.removeItem(SIGN_IN_KEY);
        return stored ? JSON.parse(stored) : null;
    } catch (e) {
        return null;
    }
}

async function startOidcLogin() {
    if (!globalThis.crypto?.subtle) throw new Error(SSO_ADDRESS);
    const codeVerifier = randomToken();
    const state = randomToken();
    const page = requestedPage ?? currentPage(location.pathname, location.hash);
    sessionStorage.setItem(SIGN_IN_KEY, JSON.stringify({ codeVerifier, state, page }));
    const res = await postJson('/auth/startOidcLogin', {
        redirectUri: `${location.origin}${basePath(location.pathname)}/admin`,
        codeChallenge: await challengeOf(codeVerifier),
        state,
    });
    if (res.status === 429) throw throttled(res, 'sign-in attempts');
    if (res.status === 400) throw new Error(SSO_ADDRESS);
    if (!res.ok) throw new Error(await errorText(res));
    const { authorizationUrl } = await res.json();
    if (!isWebAddress(authorizationUrl)) throw new Error('The server answered with an unusable sign-in address.');
    location.assign(authorizationUrl);
}

async function finishOidcLogin(answer) {
    history.replaceState(history.state, '', `${location.pathname}${withoutAnswer(location.search)}${location.hash}`);
    const pending = takePendingSignIn();
    if (!pending || pending.state !== answer.state) return { notice: SSO_UNKNOWN };
    requestedPage = returnPage(pending.page);
    if (answer.error) return { notice: answer.description || `Sign-in failed (${answer.error}).` };
    try {
        const res = await postJson('/auth/finishOidcLogin', { code: answer.code, codeVerifier: pending.codeVerifier });
        if (res.status === 429) throw throttled(res, 'sign-in attempts');
        if (!res.ok) throw new Error(await errorText(res));
        storeTokens(await res.json());
        return await enterSession();
    } catch (e) {
        return { notice: e.message || 'Sign-in failed.' };
    }
}

async function resumeSession() {
    const onStartPage = location.pathname === `${basePath(location.pathname)}/admin`;
    const answer = onStartPage ? parseAnswer(location.search) : null;
    if (answer) return finishOidcLogin(answer);
    requestedPage = returnPage(new URLSearchParams(location.search).get('next'));
    const result = await checkSession();
    if (!result.user) return requestedPage ? { notice: result.notice ?? CONTINUE_SIGN_IN } : result;
    return leaveForRequestedPage() ? { leaving: true } : result;
}

export function startSession() {
    startup ??= resumeSession();
    return startup;
}

async function loadScreen() {
    try {
        const res = await fetch('/auth/loginOptions', { signal: AbortSignal.timeout(OPTIONS_TIMEOUT_MS) });
        return screenFor(res.ok ? await res.json() : null);
    } catch (e) {
        return screenFor(null);
    }
}

export function Login({ notice, onLoggedIn }) {
    const [screen, setScreen] = useState(null);
    const [username, setUsername] = useState('');
    const [password, setPassword] = useState('');
    const [error, setError] = useState(notice);
    const [busy, setBusy] = useState(null);

    useEffect(() => setError(notice), [notice]);

    useEffect(() => {
        loadScreen().then(setScreen);
        const restored = e => {
            if (e.persisted) setBusy(null);
        };
        window.addEventListener('pageshow', restored);
        return () => window.removeEventListener('pageshow', restored);
    }, []);

    const submit = async e => {
        e.preventDefault();
        if (!screen?.password) return;
        setBusy('password');
        setError(null);
        try {
            const res = await postJson('/authenticate', { username, password });
            if (res.status === 429) throw throttled(res, 'failed attempts');
            if (res.status === 401) throw new Error('Wrong username or password.');
            if (!res.ok) throw new Error(await errorText(res));
            storeTokens(await res.json());
            const result = await enterSession();
            if (result.user) {
                setPassword('');
                onLoggedIn(result.user);
            } else if (!result.leaving) {
                setError(result.notice);
            }
        } catch (err) {
            setError(err.message || 'Sign-in failed.');
        } finally {
            setBusy(null);
        }
    };

    const signInWithProvider = async () => {
        setBusy('sso');
        setError(null);
        try {
            await startOidcLogin();
        } catch (err) {
            setError(err.message || 'Sign-in failed.');
            setBusy(null);
        }
    };

    const alert = error && html`<div class="errbox" role="alert">${error}</div>`;
    const sso = screen?.sso && html`
        <button class=${`btn${screen.ssoFirst ? ' primary' : ''}`} type="button" disabled=${busy !== null} onClick=${signInWithProvider}>
            ${busy === 'sso' ? 'Redirecting…' : `Sign in with ${screen.sso.label}`}
        </button>`;
    const fields = screen?.password && html`
        <label class="field">Username
            <input type="text" autocomplete="username" required value=${username}
                onInput=${e => setUsername(e.currentTarget.value)} />
        </label>
        <label class="field">Password
            <input type="password" autocomplete="current-password" required value=${password}
                onInput=${e => setPassword(e.currentTarget.value)} />
        </label>
        ${!screen.sso && alert}
        <button class=${`btn${screen.ssoFirst ? '' : ' primary'}`} type="submit" disabled=${busy !== null}>
            ${busy === 'password' ? 'Signing in…' : 'Sign in'}
        </button>`;
    const divider = sso && fields && html`<div class="login-or muted">or</div>`;

    return html`
        <div class="login-wrap">
            <form class="card login" onSubmit=${submit} aria-labelledby="login-title">
                <h1 id="login-title">Synara admin</h1>
                <p class="muted">Sign in with an administrator account to manage this server.</p>
                ${!screen && html`<div class="muted" role="status">Loading…</div>`}
                ${screen?.sso && alert}
                ${screen?.ssoFirst ? [sso, divider, fields] : [fields, divider, sso]}
            </form>
        </div>`;
}
