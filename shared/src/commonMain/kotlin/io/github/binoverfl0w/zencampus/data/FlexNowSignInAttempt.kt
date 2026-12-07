package io.github.binoverfl0w.zencampus.data

import io.ktor.http.Url
import kotlin.random.Random

/** Fills FlexNow's own STUDIS sign-in form (`/FN2AUTH/login.jsp`) with a saved university user name and password. */
internal class FlexNowSignInAttempt(
    private val entry: SavedSignIn,
    private val rejection: String,
    private val originForPage: (String) -> String? = ::flexNowSignInOrigin,
    private val fixture: Boolean = false,
) : SignInAttempt {
    private val token = Random.nextLong().toULong().toString(16)
    private var origin: String? = null

    override fun scriptForPage(url: String): String? {
        val site = originForPage(url) ?: return null
        if (!fixture && site != entry.site) return null
        if (origin == null) origin = site
        if (origin != site) return null
        return flexNowSignInScript(site, token, entry.username, entry.password, rejection)
    }
}

/**
 * The form is `form#loginForm`, posted to `/FN2AUTH/FN2AuthServlet?op=Login`, with one text field for the user name and
 * one password field; FlexNow submits it from a link, so the script submits the form itself after checking its
 * action again. A second sign-in form after a submission means FlexNow rejected the entry: the script stops and says so.
 */
internal fun flexNowSignInScript(origin: String, token: String, username: String, password: String, rejection: String): String = """
    (() => {
        const host = ${scriptString(Url(origin).host)};
        const origin = ${scriptString(origin)};
        if (window !== window.top || location.hostname !== host || location.origin !== origin) return;

        const key = 'zencampus.signin';
        const attempt = ${scriptString(token)};
        const controllerKey = key + '.controller';
        if (window[controllerKey]?.token === attempt) return;
        window[controllerKey]?.stop();
        if (sessionStorage.getItem(key) !== attempt + ':rejected') {
            document.getElementById('zencampus-saved-sign-in-error')?.remove();
        }

        let password = ${scriptString(password)};
        const username = ${scriptString(username)};
        const visible = field => field && field.getClientRects().length > 0 &&
            getComputedStyle(field).visibility === 'visible' && !field.closest('[aria-hidden="true"], [inert]');
        const usable = field => visible(field) && !field.disabled && !field.readOnly;
        const set = (field, value) => {
            Object.getOwnPropertyDescriptor(HTMLInputElement.prototype, 'value').set.call(field, value);
            field.dispatchEvent(new Event('input', { bubbles: true }));
            field.dispatchEvent(new Event('change', { bubbles: true }));
        };
        const allowedAction = form => {
            const action = new URL(form.getAttribute('action') || location.href, location.href);
            return form.method.toLowerCase() === 'post' && action.origin === origin && !action.username && !action.password &&
                action.pathname.split(';')[0] === '/FN2AUTH/FN2AuthServlet' && action.searchParams.get('op') === 'Login';
        };
        const reject = () => {
            sessionStorage.setItem(key, attempt + ':rejected');
            if (document.getElementById('zencampus-saved-sign-in-error')) return;
            const notice = document.createElement('p');
            notice.id = 'zencampus-saved-sign-in-error';
            notice.setAttribute('role', 'alert');
            notice.style.cssText = 'margin:0;padding:12px;background:#fff4ce;color:#241a09;';
            notice.textContent = ${scriptString(rejection)};
            document.body.prepend(notice);
        };
        let submittedForm = null;
        const update = () => {
            const state = sessionStorage.getItem(key);
            const form = document.querySelector('form#loginForm');
            if (!form || !visible(form)) return;
            if (state === attempt + ':rejected' || (state === attempt + ':submitted' && submittedForm !== form)) {
                password = '';
                reject();
                return;
            }
            if (state === attempt + ':submitted') return;

            // Fail closed on anything but exactly one user name field and one password field.
            const fields = Array.from(form.elements).filter(field => field instanceof HTMLInputElement && usable(field));
            const secrets = fields.filter(field => field.type === 'password');
            const users = fields.filter(field => field.type === 'text' && field.name !== '' &&
                !/otp|code|token|factor|authenticator|pin|tan/i.test(field.name + ' ' + field.id));
            if (users.length !== 1 || secrets.length !== 1 || !allowedAction(form)) return;
            const [user] = users;
            const [secret] = secrets;
            if (secret.value) return;
            document.getElementById('zencampus-saved-sign-in-error')?.remove();
            sessionStorage.setItem(key, attempt + ':submitted');
            submittedForm = form;
            set(user, username);
            set(secret, password);
            password = '';
            if (user.form === form && secret.form === form && allowedAction(form)) form.requestSubmit();
            else reject();
        };
        const observer = new MutationObserver(run);
        window[controllerKey] = { token: attempt, stop: () => { password = ''; observer.disconnect(); } };
        function run() {
            try { update(); } catch (_) { password = ''; observer.disconnect(); }
        }
        observer.observe(document.body, { childList: true, subtree: true, attributes: true, characterData: true });
        run();
    })();
""".trimIndent()
