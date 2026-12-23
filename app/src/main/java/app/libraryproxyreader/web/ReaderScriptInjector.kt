package app.libraryproxyreader.web

import app.libraryproxyreader.ReaderFont
import app.libraryproxyreader.ReaderTheme
import app.libraryproxyreader.data.ReaderPreferences
import app.libraryproxyreader.reader.SearchHelper
import app.libraryproxyreader.reader.SearchRequest
import org.json.JSONObject
import java.net.URLEncoder

object ReaderScriptInjector {

    /**
     * How long to wait for a page to render. A preload (15 s timeout) can be upgraded to a
     * visible load (30 s more), so the chapter script must outlive both.
     */
    private const val EXTRACT_TIMEOUT_MS = 45_000
    private const val START_URL_TIMEOUT_MS = 20_000
    private const val NAV_LINK_WAIT_MS = 500
    private const val STYLE_WAIT_MS = 1_000
    private const val NO_NAV_LINK_WAIT_MS = 1_500

    fun buildApplyStyleScript(prefs: ReaderPreferences, isNightUi: Boolean = false): String {
        val css = buildReaderCss(prefs, isNightUi)
        val escapedCss = JSONObject.quote(css)
        return """
            (function() {
                var styleId = 'oreilly-wrapper-reader-style';
                var existing = document.getElementById(styleId);
                if (!existing) {
                    existing = document.createElement('style');
                    existing.id = styleId;
                    (document.head || document.documentElement).appendChild(existing);
                }
                existing.textContent = $escapedCss;
            })();
        """.trimIndent()
    }

    fun buildScrollTrackerScript(): String = """
        (function() {
            if (window.__oreillyWrapperScrollInstalled) return;
            window.__oreillyWrapperScrollInstalled = true;
            var timer = null;
            function sendProgress() {
                var doc = document.documentElement;
                var body = document.body;
                var scrollTop = window.pageYOffset || doc.scrollTop || (body ? body.scrollTop : 0) || 0;
                var scrollHeight = Math.max(
                    doc.scrollHeight || 0,
                    body ? body.scrollHeight : 0
                );
                var clientHeight = window.innerHeight || doc.clientHeight || 1;
                var maxScroll = Math.max(1, scrollHeight - clientHeight);
                var pct = Math.min(100, Math.max(0, Math.round((scrollTop / maxScroll) * 100)));
                if (window.ReaderBridge && window.ReaderBridge.reportScroll) {
                    window.ReaderBridge.reportScroll(window.location.href, pct);
                }
            }
            window.addEventListener('scroll', function() {
                if (timer) clearTimeout(timer);
                timer = setTimeout(sendProgress, 350);
            }, { passive: true });
            window.addEventListener('beforeunload', sendProgress);
            setTimeout(sendProgress, 1200);
        })();
    """.trimIndent()

    fun buildRestoreScrollScript(percent: Int): String {
        val clamped = percent.coerceIn(0, 100)
        return """
            (function() {
                if ($clamped <= 2) return;
                window.__oreillyIgnoreBoundariesUntil = Date.now() + 2000;
                function shouldAbort() {
                    return window.__oreillyIgnoreScrollRestore === true ||
                        (window.location.hash && window.location.hash.length > 1);
                }
                function scrollToPct() {
                    if (shouldAbort()) return;
                    var doc = document.documentElement;
                    var body = document.body;
                    var scrollHeight = Math.max(doc.scrollHeight || 0, body ? body.scrollHeight : 0);
                    var clientHeight = window.innerHeight || doc.clientHeight || 1;
                    var target = Math.round(Math.max(0, scrollHeight - clientHeight) * ($clamped / 100.0));
                    window.__oreillyIgnoreBoundariesUntil = Date.now() + 1200;
                    window.scrollTo({ top: target, behavior: 'auto' });
                }
                setTimeout(scrollToPct, 450);
                setTimeout(scrollToPct, 1200);
            })();
        """.trimIndent()
    }

    fun buildScrollToFragmentScript(fragment: String): String {
        val qFrag = JSONObject.quote(fragment)
        return """
            (function() {
                window.__oreillyIgnoreScrollRestore = true;
                var raw = $qFrag;
                if (!raw) return;
                var id = raw;
                try { id = decodeURIComponent(raw); } catch (e) {}
                function findTarget() {
                    var el = document.getElementById(id) || document.getElementById(raw);
                    if (!el) {
                        var named = document.getElementsByName(id);
                        if (named && named.length > 0) el = named[0];
                    }
                    if (!el && raw !== id) {
                        var namedRaw = document.getElementsByName(raw);
                        if (namedRaw && namedRaw.length > 0) el = namedRaw[0];
                    }
                    return el;
                }
                function scrollToTarget() {
                    var el = findTarget();
                    if (el && el.scrollIntoView) {
                        el.scrollIntoView({ behavior: 'auto', block: 'start' });
                        return true;
                    }
                    return false;
                }
                if (!scrollToTarget()) {
                    setTimeout(scrollToTarget, 250);
                    setTimeout(scrollToTarget, 700);
                }
            })();
        """.trimIndent()
    }

    fun buildOpenTocScript(): String = """
        (function() {
            var selectors = [
                'button[aria-label*="Table of Contents" i]',
                'button[aria-label*="Contents" i]',
                'a[aria-label*="Table of Contents" i]',
                '[data-testid*="toc" i]',
                '.t-toc-btn',
                'button[title*="Contents" i]'
            ];
            for (var i = 0; i < selectors.length; i++) {
                var el = document.querySelector(selectors[i]);
                if (el && el.offsetParent !== null) {
                    el.click();
                    return;
                }
            }
            if (window.ReaderBridge && window.ReaderBridge.reportFeedback) {
                window.ReaderBridge.reportFeedback('No TOC button found on this page');
            }
        })();
    """.trimIndent()

    fun buildOpenSearchScript(): String = """
        (function() {
            var selectors = [
                'input[type="search"]',
                'input[placeholder*="Search" i]',
                'button[aria-label*="Search" i]',
                'a[href*="/search/"]',
                '[data-testid*="search" i]'
            ];
            for (var i = 0; i < selectors.length; i++) {
                var el = document.querySelector(selectors[i]);
                if (el && el.offsetParent !== null) {
                    if (el.tagName === 'INPUT') {
                        el.focus();
                        el.scrollIntoView({ behavior: 'smooth', block: 'center' });
                    } else {
                        el.click();
                    }
                    return;
                }
            }
            if (window.ReaderBridge && window.ReaderBridge.reportFeedback) {
                window.ReaderBridge.reportFeedback('No search control found on this page');
            }
        })();
    """.trimIndent()

    fun buildPrevChapterScript(): String = """
        (function() {
            var selectors = [
                '[class*="_prevContainer_"] a',
                'a[rel="prev"]',
                'a[aria-label*="Previous" i]',
                'button[aria-label*="Previous" i]',
                '[data-testid*="prev" i]',
                '.t-prev-chapter',
                '.prev-chapter a'
            ];
            for (var i = 0; i < selectors.length; i++) {
                var el = document.querySelector(selectors[i]);
                if (el && el.offsetParent !== null) {
                    el.click();
                    return;
                }
            }
            if (window.ReaderBridge && window.ReaderBridge.reportFeedback) {
                window.ReaderBridge.reportFeedback('No previous chapter link on this page');
            }
        })();
    """.trimIndent()

    fun buildNextChapterScript(): String = """
        (function() {
            var selectors = [
                '[class*="_nextContainer_"] a',
                'a[rel="next"]',
                'a[aria-label*="Next" i]',
                'button[aria-label*="Next" i]',
                '[data-testid*="next" i]',
                '.t-next-chapter',
                '.next-chapter a'
            ];
            for (var i = 0; i < selectors.length; i++) {
                var el = document.querySelector(selectors[i]);
                if (el && el.offsetParent !== null) {
                    el.click();
                    return;
                }
            }
            if (window.ReaderBridge && window.ReaderBridge.reportFeedback) {
                window.ReaderBridge.reportFeedback('No next chapter link on this page');
            }
        })();
    """.trimIndent()

    fun buildSessionCheckScript(): String = """
        (function() {
            try {
                var host = (window.location.hostname || '').toLowerCase();
                var path = (window.location.pathname || '').toLowerCase();
                var hasReaderContent = !!document.querySelector('#sbo-rt-content, .sbo-rt-content');
                var text = hasReaderContent ? '' : ((document.body && document.body.innerText) || '').toLowerCase();
                var isOreillyHost = host.indexOf('oreilly.com') !== -1 || host.indexOf('oreilly-com') !== -1;
                var looksLikeLogin =
                    (isOreillyHost && (
                        path.indexOf('/member/login') !== -1 ||
                        path.indexOf('/login') !== -1
                    )) ||
                    text.indexOf('your session has expired') !== -1 ||
                    text.indexOf('sign in to continue reading') !== -1;
                if (looksLikeLogin && window.ReaderBridge && window.ReaderBridge.reportSessionExpired) {
                    window.ReaderBridge.reportSessionExpired();
                }
            } catch (e) {}
        })();
    """.trimIndent()

    /** Global the capability check writes its JSON result (`{ok, origin}`) into for polling. */
    const val CAPABILITY_RESULT_VAR = "window.__oreillyCapResult"

    fun buildResetCapabilityResultScript(): String = "$CAPABILITY_RESULT_VAR = '';"

    fun buildReadCapabilityResultScript(): String = "$CAPABILITY_RESULT_VAR || ''"

    /**
     * Verifies the session by capability (chapter content present, or the search API returns
     * JSON) rather than trusting the URL, so interstitials like /library-access/ don't falsely
     * unlock the app. Writes `{ok, origin}` to [CAPABILITY_RESULT_VAR].
     */
    fun buildSessionCapabilityCheckScript(): String = """
        (function() {
            var finished = false;
            function done(ok, origin) {
                if (finished) return;
                finished = true;
                $CAPABILITY_RESULT_VAR = JSON.stringify({ ok: ok, origin: origin || '' });
            }
            if (document.querySelector('#sbo-rt-content, .sbo-rt-content')) {
                done(true, window.location.origin);
                return;
            }
            fetch('/api/v2/search/?query=a&limit=1', { credentials: 'include' })
                .then(function(r) {
                    if (!r.ok) return null;
                    var ct = (r.headers.get('content-type') || '').toLowerCase();
                    if (ct.indexOf('json') === -1) return null;
                    return r.json();
                })
                .then(function(data) {
                    if (data && Array.isArray(data.results)) {
                        done(true, window.location.origin);
                    } else {
                        done(false, '');
                    }
                })
                .catch(function() { done(false, ''); });
            setTimeout(function() { done(false, ''); }, 5000);
        })();
    """.trimIndent()

    /** Returns `true` when an EZproxy page says logins were suspended after too many attempts. */
    fun buildDetectProxySuspensionScript(): String =
        "(function(){return ((document.body&&document.body.innerText)||'').toLowerCase().indexOf('docs/suspend.htm')!==-1;})()"

    /**
     * Resolves the starting chapter URL (e.g. preface01.html / ch01.xhtml) from a book
     * overview page (/library/view/<slug>/<isbn>/) which has no #sbo-rt-content.
     */
    fun buildResolveBookStartChapterScript(): String = """
        (function() {
            var currentKey = window.location.href.split('#')[0];
            if (window.__oreillyResolvingStartUrl === currentKey) return;
            window.__oreillyResolvingStartUrl = currentKey;

            var match = window.location.pathname.match(/^(\/library\/view\/[^\/]+\/[^\/]+\/)/i);
            if (!match) {
                if (window.ReaderBridge && window.ReaderBridge.reportBookStartUrl) {
                    window.ReaderBridge.reportBookStartUrl('', currentKey);
                }
                return;
            }
            var bookPrefix = match[1].toLowerCase();
            var done = false;
            var observer = null;
            var timeoutId = null;

            function cleanup() {
                if (observer) {
                    try { observer.disconnect(); } catch (e) {}
                    observer = null;
                }
                if (timeoutId) {
                    clearTimeout(timeoutId);
                    timeoutId = null;
                }
            }

            function findStartHref() {
                var links = document.querySelectorAll('a[href]');
                var fallback = '';
                for (var i = 0; i < links.length; i++) {
                    var href = '';
                    try { href = new URL(links[i].getAttribute('href'), window.location.href).href; } catch (e) { continue; }
                    var path = '';
                    try { path = new URL(href).pathname; } catch (e) { continue; }
                    var lowerPath = path.toLowerCase();
                    if (lowerPath.indexOf(bookPrefix) !== 0) continue;
                    var rest = lowerPath.slice(bookPrefix.length);
                    if (!rest || rest === '/' || !/\.(x?html|htm)(?:$|[?#])/i.test(rest)) continue;
                    var text = (links[i].textContent || '').trim().toLowerCase();
                    if (/^(start|start reading|continue|continue reading|read)\b/.test(text)) {
                        return href;
                    }
                    if (!fallback) fallback = href;
                }
                return fallback;
            }

            function tryResolve() {
                if (done) return true;
                var href = findStartHref();
                if (!href) return false;
                done = true;
                cleanup();
                if (window.ReaderBridge && window.ReaderBridge.reportBookStartUrl) {
                    window.ReaderBridge.reportBookStartUrl(href, currentKey);
                }
                return true;
            }

            if (tryResolve()) return;

            observer = new MutationObserver(function() {
                tryResolve();
            });
            try {
                observer.observe(document.documentElement || document.body, {
                    childList: true,
                    subtree: true
                });
            } catch (e) {}

            timeoutId = setTimeout(function() {
                if (!done) {
                    done = true;
                    cleanup();
                    if (window.ReaderBridge && window.ReaderBridge.reportBookStartUrl) {
                        window.ReaderBridge.reportBookStartUrl('', currentKey);
                    }
                }
            }, $START_URL_TIMEOUT_MS);
        })();
    """.trimIndent()

    /**
     * Shared JS helper that defines `__flattenToc(data, origin, bookPrefix)` to flatten O'Reilly
     * /table-of-contents/ nodes into `{url, file, title, duration, depth}` entries.
     * Uses explicit function parameters (no `var` shadowing of outer `bookPrefix` / `target`),
     * splits `#fragment` before `?query`, handles `reference_id`, `ourn`, and fallback
     * `web_url`/`href`/`url` fields, and preserves fragments across nested structures.
     */
    private fun buildTocFlattenerJs(): String = """
        function __flattenToc(data, origin, bookPrefix) {
            var items = [];
            var seenUrls = {};

            function splitFrag(s) {
                var raw = String(s || '');
                var hashIdx = raw.indexOf('#');
                var filePart = hashIdx !== -1 ? raw.substring(0, hashIdx) : raw;
                var fragPart = hashIdx !== -1 ? raw.substring(hashIdx + 1) : '';
                return {
                    file: filePart.split('?')[0],
                    fragment: fragPart
                };
            }

            function extractTarget(node) {
                var refId = String(node.reference_id || '');
                var ourn = String(node.ourn || '');
                var rawHref = String(node.web_url || node.href || node.url || '');
                var file = '';
                var fragment = '';

                if (refId.indexOf('-/') !== -1) {
                    var refParts = splitFrag(refId.split('-/')[1]);
                    file = refParts.file;
                    fragment = refParts.fragment;
                }
                if (ourn.indexOf(':chapter:') !== -1) {
                    var ournParts = splitFrag(ourn.split(':chapter:')[1]);
                    if (!file) file = ournParts.file;
                    if (!fragment && ournParts.fragment) fragment = ournParts.fragment;
                }

                if (!file && rawHref) {
                    try {
                        var hrefPath = rawHref;
                        var hash = '';
                        if (/^https?:\/\//i.test(rawHref) || rawHref.charAt(0) === '/') {
                            var u = new URL(rawHref, origin);
                            hrefPath = u.pathname || '';
                            hash = (u.hash || '').replace(/^#+/, '');
                        } else {
                            var hp = splitFrag(rawHref);
                            hrefPath = hp.file;
                            hash = hp.fragment;
                        }
                        var lowerPath = hrefPath.toLowerCase();
                        var lowerPrefix = bookPrefix.toLowerCase();
                        if (lowerPath.indexOf(lowerPrefix) === 0) {
                            file = hrefPath.substring(bookPrefix.length);
                        } else {
                            var lpMatch = hrefPath.match(/^\/library\/view\/[^\/]+\/[^\/]+\/(.+)$/i);
                            if (lpMatch) {
                                file = lpMatch[1];
                            } else if (hrefPath.charAt(0) !== '/') {
                                file = hrefPath;
                            }
                        }
                        if (!fragment && hash) fragment = hash;
                    } catch (e) {}
                }

                if (!fragment && rawHref.indexOf('#') !== -1) {
                    fragment = rawHref.substring(rawHref.indexOf('#') + 1);
                }
                if (!fragment && node.fragment) {
                    fragment = String(node.fragment).replace(/^#+/, '');
                }

                file = String(file || '').replace(/^\.\//, '').replace(/^\/+/, '').split('#')[0].split('?')[0];
                if (!file || /^\/?api\//i.test(file)) return null;
                return { file: file, fragment: fragment };
            }

            function walk(nodes, depth) {
                if (!Array.isArray(nodes) || depth > 8) return;
                for (var i = 0; i < nodes.length; i++) {
                    var node = nodes[i];
                    if (!node) continue;
                    var entry = extractTarget(node);
                    if (entry) {
                        var fullUrl = origin + bookPrefix + entry.file + (entry.fragment ? '#' + entry.fragment : '');
                        if (!seenUrls[fullUrl]) {
                            seenUrls[fullUrl] = true;
                            items.push({
                                url: fullUrl,
                                file: entry.file,
                                title: String(node.title || entry.file).trim(),
                                duration: Math.max(0, Number(node.duration) || 0),
                                depth: depth
                            });
                        }
                        if (Array.isArray(node.children) && node.children.length > 0) {
                            walk(node.children, depth + 1);
                        }
                    } else if (Array.isArray(node.children) && node.children.length > 0) {
                        walk(node.children, depth);
                    }
                }
            }

            walk(data, 0);
            return items;
        }
    """.trimIndent()

    /**
     * Passively taps responses the site's own frontend already fetches (zero extra network requests).
     * Captures /table-of-contents/ JSON responses via Response.clone() / XHR load event without
     * altering, delaying, or re-issuing any request.
     */
    fun buildPassiveTocObserverScript(): String = """
        (function() {
            if (window.__oreillyPassiveTocInstalled) return;
            window.__oreillyPassiveTocInstalled = true;

            function handleTocPayload(reqUrl, data) {
                try {
                    if (!Array.isArray(data) || data.length === 0) return;
                    var pathMatch = window.location.pathname.match(/^(\/library\/view\/[^\/]+\/[^\/]+)(?:\/|$)/i);
                    var bookPrefix = pathMatch ? (pathMatch[1] + '/') : '';
                    if (!bookPrefix) return;
                    ${buildTocFlattenerJs()}
                    var items = __flattenToc(data, window.location.origin, bookPrefix);
                    if (items.length > 0 && window.ReaderBridge && window.ReaderBridge.reportBookToc) {
                        window.ReaderBridge.reportBookToc(JSON.stringify({
                            bookKey: bookPrefix.toLowerCase(),
                            items: items
                        }));
                    }
                } catch (e) {}
            }

            function isTocUrl(u) {
                return String(u || '').indexOf('/table-of-contents/') !== -1;
            }

            if (typeof window.fetch === 'function') {
                var origFetch = window.fetch;
                window.fetch = function() {
                    var arg = arguments[0];
                    var reqUrl = (typeof arg === 'string') ? arg : (arg && arg.url ? arg.url : '');
                    var promise = origFetch.apply(this, arguments);
                    if (isTocUrl(reqUrl)) {
                        promise.then(function(res) {
                            try {
                                if (res && res.ok) {
                                    res.clone().json().then(function(data) {
                                        handleTocPayload(reqUrl, data);
                                    }).catch(function() {});
                                }
                            } catch (e) {}
                        }).catch(function() {});
                    }
                    return promise;
                };
            }

            if (typeof XMLHttpRequest === 'function') {
                var origOpen = XMLHttpRequest.prototype.open;
                var origSend = XMLHttpRequest.prototype.send;
                XMLHttpRequest.prototype.open = function(method, url) {
                    this.__oreillyUrl = url;
                    return origOpen.apply(this, arguments);
                };
                XMLHttpRequest.prototype.send = function() {
                    if (isTocUrl(this.__oreillyUrl)) {
                        var self = this;
                        self.addEventListener('load', function() {
                            try {
                                if (self.status >= 200 && self.status < 300 && self.responseText) {
                                    handleTocPayload(self.__oreillyUrl, JSON.parse(self.responseText));
                                }
                            } catch (e) {}
                        }, { once: true });
                    }
                    return origSend.apply(this, arguments);
                };
            }
        })();
    """.trimIndent()

    /**
     * Captures readable CSS rules and cross-origin stylesheet hrefs from the live page
     * (without issuing extra fetches) for the debug "View original layout" static WebView.
     */
    fun buildCapturePageStylesScript(): String = """
        (function() {
            var startedAt = Date.now();
            var url = window.location.href.split('#')[0];
            if (window.__oreillyStylesCapturedUrl === url) return;
            // Claimed up front: this runs at commit and again at page finish.
            window.__oreillyStylesCapturedUrl = url;
            var done = false;

            function absUrl(raw, base) {
                if (!raw) return raw;
                var trimmed = String(raw).trim();
                if (!trimmed || /^(data:|blob:|about:|#|https?:\/\/)/i.test(trimmed)) return trimmed;
                try { return new URL(trimmed, base || window.location.href).href; } catch (e) { return trimmed; }
            }

            function rewriteCssUrls(cssText, baseHref) {
                if (!cssText || !baseHref) return cssText || '';
                return cssText.replace(/url\(\s*(["']?)([^"')]+)\1\s*\)/gi, function(m, q, path) {
                    var abs = absUrl(path, baseHref);
                    return 'url(' + q + abs + q + ')';
                });
            }

            function allLinksLoaded() {
                var links = document.querySelectorAll('link[rel~="stylesheet" i][href]');
                for (var i = 0; i < links.length; i++) {
                    if (!links[i].sheet) return false;
                }
                return true;
            }

            function findContentEl() {
                return document.querySelector('#sbo-rt-content') || document.querySelector('.sbo-rt-content');
            }

            function isReady() {
                var contentEl = findContentEl();
                var hasContent = !!(contentEl && (contentEl.innerHTML || '').trim().length >= 30);
                return hasContent && allLinksLoaded();
            }

            function capture(timedOut) {
                if (done) return;
                done = true;
                var orderedSheets = [];
                var seenHrefs = {};
                var readableCount = 0;
                var blockedCount = 0;
                var totalChars = 0;
                var sheets = document.styleSheets || [];

                for (var i = 0; i < sheets.length; i++) {
                    var s = sheets[i];
                    if (s.disabled) continue;
                    var href = s.href || '';
                    var media = '';
                    try { media = (s.media && s.media.mediaText) ? String(s.media.mediaText).trim() : ''; } catch (e) {}
                    if (media === 'all') media = '';
                    try {
                        var rules = s.cssRules;
                        if (rules && rules.length > 0) {
                            readableCount++;
                            var block = [];
                            for (var r = 0; r < rules.length; r++) {
                                block.push(rewriteCssUrls(rules[r].cssText || '', href || url));
                            }
                            var cssText = block.join('\n');
                            totalChars += cssText.length;
                            orderedSheets.push({
                                kind: 'inline',
                                css: cssText,
                                media: media
                            });
                        }
                    } catch (e) {
                        blockedCount++;
                        if (href && !seenHrefs[href]) {
                            seenHrefs[href] = true;
                            orderedSheets.push({
                                kind: 'link',
                                href: href,
                                media: media
                            });
                        }
                    }
                }

                var contentEl = findContentEl();
                var contentFound = !!(contentEl && (contentEl.innerHTML || '').trim().length >= 30);
                var contentId = contentEl ? (contentEl.id || '') : '';
                var contentClass = contentEl ? (contentEl.className || '') : '';
                var ancestors = [];
                if (contentEl && contentEl.parentElement) {
                    var cur = contentEl.parentElement;
                    while (cur && cur.tagName && cur.tagName.toLowerCase() !== 'body' && cur.tagName.toLowerCase() !== 'html' && ancestors.length < 8) {
                        ancestors.unshift({
                            tag: cur.tagName.toLowerCase(),
                            id: cur.id || '',
                            cls: (typeof cur.className === 'string' ? cur.className : '')
                        });
                        cur = cur.parentElement;
                    }
                }

                var rootFs = '';
                try { rootFs = window.getComputedStyle(document.documentElement).fontSize || ''; } catch (e) {}
                var payload = {
                    url: url,
                    sheets: orderedSheets,
                    readableCount: readableCount,
                    blockedCount: blockedCount,
                    waitMs: Date.now() - startedAt,
                    cssBytes: totalChars,
                    contentFound: contentFound,
                    timedOut: !!timedOut,
                    rootFontSize: rootFs,
                    contentId: contentId,
                    contentClass: (typeof contentClass === 'string' ? contentClass : ''),
                    htmlClass: document.documentElement ? (document.documentElement.className || '') : '',
                    bodyClass: document.body ? (document.body.className || '') : '',
                    ancestors: ancestors
                };
                if (window.ReaderBridge && window.ReaderBridge.reportPageStyles) {
                    window.ReaderBridge.reportPageStyles(JSON.stringify(payload));
                }
            }

            if (isReady()) {
                capture(false);
                return;
            }
            var timer = setInterval(function() {
                if (isReady()) {
                    clearInterval(timer);
                    capture(false);
                } else if ((Date.now() - startedAt) >= 1500) {
                    clearInterval(timer);
                    capture(true);
                }
            }, 100);
        })();
    """.trimIndent()

    /**
     * Captures clean chapter content using a MutationObserver (extracts the exact millisecond
     * #sbo-rt-content renders, with no 400ms polling delay), strips <script>/inline event
     * handlers for safety, and collects real Prev/Next URLs and TOC links.
     */
    fun buildExtractChapterScript(): String {
        val sanitizerJs = buildSanitizerJs()
        return """
        (function() {
            var currentKey = window.location.href.split('#')[0];
            if (window.__oreillyExtractingUrl === currentKey) return;
            window.__oreillyExtractingUrl = currentKey;

            var done = false;
            var observer = null;
            var timeoutId = null;
            var navWaitId = null;
            var navWaitOver = false;
            var navWaitMs = 0;
            var styleWaitId = null;
            var styleWaitOver = false;
            var stylePollId = null;

            function cleanup() {
                if (observer) {
                    try { observer.disconnect(); } catch (e) {}
                    observer = null;
                }
                if (timeoutId) {
                    clearTimeout(timeoutId);
                    timeoutId = null;
                }
                if (navWaitId) {
                    clearTimeout(navWaitId);
                    navWaitId = null;
                }
                if (styleWaitId) {
                    clearTimeout(styleWaitId);
                    styleWaitId = null;
                }
                if (stylePollId) {
                    clearTimeout(stylePollId);
                    stylePollId = null;
                }
            }

            $sanitizerJs

            function absUrl(href) {
                if (!href) return '';
                try { return new URL(href, window.location.href).href; } catch (e) { return ''; }
            }

            function tryExtract() {
                if (done) return true;
                var contentEl = document.querySelector('#sbo-rt-content') || document.querySelector('.sbo-rt-content');
                // While waiting for links the text is already known to be there.
                if (!contentEl || (!navWaitId && (contentEl.innerHTML || '').trim().length < 30)) {
                    return false;
                }
                var prevEl = document.querySelector('[class*="_prevContainer_"] a, a[rel="prev"], .t-prev-chapter, .prev-chapter a');
                var nextEl = document.querySelector('[class*="_nextContainer_"] a, a[rel="next"], .t-next-chapter, .next-chapter a');

                // The Prev/Next links can render after the text. They render together, so one alone
                // (first or last chapter) needs only a short wait; none at all gets a longer one.
                if ((!prevEl || !nextEl) && !navWaitOver) {
                    var wait = (prevEl || nextEl) ? $NAV_LINK_WAIT_MS : $NO_NAV_LINK_WAIT_MS;
                    if (!navWaitId || wait < navWaitMs) {
                        if (navWaitId) clearTimeout(navWaitId);
                        navWaitMs = wait;
                        navWaitId = setTimeout(function() {
                            navWaitOver = true;
                            tryExtract();
                        }, wait);
                    }
                    return false;
                }
                // The page may have emptied the text while we waited for the links.
                if ((contentEl.innerHTML || '').trim().length < 30) return false;
                // List markers depend on the publisher's stylesheet: give it a moment to load.
                if (!styleWaitOver && contentEl.querySelector('li') &&
                    [].some.call(document.querySelectorAll('link[rel~="stylesheet"][href]'), function(l) { return !l.sheet && !l.disabled; })) {
                    if (!styleWaitId) {
                        styleWaitId = setTimeout(function() {
                            styleWaitOver = true;
                            tryExtract();
                        }, $STYLE_WAIT_MS);
                    }
                    if (!stylePollId) {
                        stylePollId = setTimeout(function() {
                            stylePollId = null;
                            tryExtract();
                        }, 100);
                    }
                    return false;
                }
                done = true;
                cleanup();

                // Extract book prefix e.g. /library/view/<slug>/<isbn>/
                var m = window.location.pathname.match(/(\/library\/view\/[^\/]+\/[^\/]+\/)/);
                var bookPrefix = m ? m[1] : '';
                var toc = [];
                var seen = {};
                if (bookPrefix) {
                    var allLinks = document.querySelectorAll('a[href]');
                    for (var i = 0; i < allLinks.length; i++) {
                        var a = allLinks[i];
                        var rawHref = a.getAttribute('href') || '';
                        if (rawHref.indexOf(bookPrefix) === -1) continue;
                        var label = (a.innerText || a.textContent || '').replace(/\s+/g, ' ').trim();
                        if (!label || label.toLowerCase() === 'previous' || label.toLowerCase() === 'next') continue;
                        var full = absUrl(rawHref);
                        if (!full || seen[full]) continue;
                        seen[full] = true;
                        toc.push({
                            title: label.slice(0, 120),
                            url: full,
                            isSub: full.indexOf('#') !== -1
                        });
                        if (toc.length >= 250) break;
                    }
                }

                var payload = {
                    url: window.location.href,
                    title: (document.title || '').trim(),
                    html: sanitizeContent(contentEl),
                    prevUrl: prevEl ? absUrl(prevEl.getAttribute('href')) : '',
                    nextUrl: nextEl ? absUrl(nextEl.getAttribute('href')) : '',
                    toc: toc
                };

                if (window.ReaderBridge && window.ReaderBridge.reportChapterData) {
                    window.ReaderBridge.reportChapterData(JSON.stringify(payload));
                }
                return true;
            }

            if (tryExtract()) return;

            // A first, uncached load can take well over a few seconds to render.
            var root = document.documentElement || document;
            if (typeof MutationObserver === 'function' && root) {
                observer = new MutationObserver(function() {
                    tryExtract();
                });
                observer.observe(root, { childList: true, subtree: true });
            }
            timeoutId = setTimeout(function() {
                if (!done) {
                    cleanup();
                    if (window.__oreillyExtractingUrl === currentKey) {
                        window.__oreillyExtractingUrl = '';
                    }
                }
            }, $EXTRACT_TIMEOUT_MS);
        })();
    """.trimIndent()
    }

    /** Content cleanup shared by navigated and fetched chapters; stamps live computed styles. */
    private fun buildSanitizerJs(): String = """
            function normalizeAlign(raw) {
                if (!raw) return '';
                var v = String(raw).toLowerCase().trim();
                if (v === 'center' || v === '-webkit-center' || v === '-moz-center') return 'center';
                if (v === 'right' || v === 'end' || v === '-webkit-right') return 'right';
                if (v === 'left' || v === 'start' || v === '-webkit-left') return 'left';
                if (v === 'justify' || v === 'justify-all') return 'justify';
                return '';
            }

            function stampComputedAlignment(origRoot, cloneRoot) {
                if (typeof window.getComputedStyle !== 'function') return;
                // Cover every container tag that ChapterHtmlParser.extractTextAlign() inspects so
                // alignment resets (e.g. centered div > left ul > li) are always preserved and
                // false class/align attribute heuristics cannot override computed CSS.
                var selector = 'h1,h2,h3,h4,h5,h6,p,blockquote,li,div,figure,figcaption,dt,dd,dl,ul,ol,section,aside,article,main,header,footer,nav';
                var origNodes = origRoot.querySelectorAll(selector);
                var cloneNodes = cloneRoot.querySelectorAll(selector);
                var count = Math.min(origNodes.length, cloneNodes.length);
                for (var i = 0; i < count; i++) {
                    var align = normalizeAlign(window.getComputedStyle(origNodes[i]).textAlign);
                    if (align) {
                        cloneNodes[i].setAttribute('data-oreilly-align', align);
                    }
                }
            }

            // Lists the publisher shows without bullets or numbers (a book's own Contents page).
            // Only the publisher's "#sbo-rt-content" rules count: the site's global CSS also
            // hides markers that it then draws itself, so computed styles can't be trusted.
            function stampHiddenMarkers(origRoot, cloneRoot) {
                var origItems = origRoot.querySelectorAll('li');
                if (!origItems.length) return;
                var cloneItems = cloneRoot.querySelectorAll('li');
                var rules = [];
                var drawnMarkers = [];
                function collect(list) {
                    for (var i = 0; i < list.length; i++) {
                        var rule = list[i];
                        if (rule.cssRules && !rule.selectorText) {
                            if (!rule.media || window.matchMedia(rule.media.mediaText).matches) collect(rule.cssRules);
                        } else if (rule.selectorText && rule.selectorText.indexOf('#sbo-rt-content') !== -1 &&
                            rule.style && rule.style.listStyleType) {
                            rules.push(rule);
                        } else if (rule.selectorText && rule.selectorText.indexOf('#sbo-rt-content') !== -1 &&
                            /::?before/.test(rule.selectorText) && /counter|^(?!""$|''$)["']/.test((rule.style && rule.style.content) || '')) {
                            // The publisher turns list-style off and draws its own numbers or bullets.
                            drawnMarkers.push(rule.selectorText.replace(/::?before/g, ''));
                        }
                    }
                }
                for (var s = 0; s < document.styleSheets.length; s++) {
                    try { collect(document.styleSheets[s].cssRules); } catch (e) {}
                }
                function declared(el) {
                    var value = '';
                    for (var i = 0; i < rules.length; i++) {
                        try {
                            if (el.matches(rules[i].selectorText)) value = rules[i].style.listStyleType;
                        } catch (e) {}
                    }
                    return (el.style && el.style.listStyleType) || value;
                }
                var rootSize = parseFloat(window.getComputedStyle(origRoot).fontSize) || 16;
                // How the publisher lays out such an entry, as multiples of the body text size:
                // left margin, first-line indent, font size, space above and below, then flags.
                function layoutOf(el) {
                    var cs = window.getComputedStyle(el);
                    var span = el.querySelector('span');
                    var text = span && span.textContent.trim() === el.textContent.trim() ? span : el;
                    var textStyle = window.getComputedStyle(text);
                    function ratio(value) { return ((parseFloat(value) || 0) / rootSize).toFixed(3); }
                    function hex(color) {
                        var m = /rgba?\((\d+), (\d+), (\d+)(?:, ([\d.]+))?\)/.exec(color || '');
                        if (!m || (m[4] !== undefined && parseFloat(m[4]) < 1)) return '';
                        return '#' + [m[1], m[2], m[3]].map(function(n) { return ('0' + (+n).toString(16)).slice(-2); }).join('');
                    }
                    var background = hex(cs.backgroundColor);
                    return [
                        ratio(cs.marginLeft), ratio(cs.textIndent), ratio(cs.fontSize),
                        ratio(cs.marginTop), ratio(cs.marginBottom),
                        /sans/i.test(textStyle.fontFamily) ? 1 : 0,
                        (parseInt(textStyle.fontWeight, 10) || 400) >= 600 ? 1 : 0,
                        background, background ? hex(textStyle.color) : ''
                    ].join(',');
                }
                // Entries with the same classes look the same: measure each kind once.
                var layouts = {};
                function cachedLayoutOf(el) {
                    var span = el.querySelector('span');
                    var key = [el.className, span ? span.className : '', el.getAttribute('style') || '',
                        !!span && span.textContent.trim() === el.textContent.trim()];
                    for (var up = el.parentElement; up && up !== origRoot; up = up.parentElement) {
                        key.push(up.tagName + '.' + up.className);
                    }
                    key = key.join('|');
                    return layouts[key] || (layouts[key] = layoutOf(el));
                }
                var count = Math.min(origItems.length, cloneItems.length);
                for (var k = 0; k < count; k++) {
                    var item = origItems[k];
                    var type = declared(item) || (item.parentElement ? declared(item.parentElement) : '');
                    var drawsOwn = drawnMarkers.some(function(selector) {
                        try {
                            return item.matches(selector) || (!!item.firstElementChild && item.firstElementChild.matches(selector));
                        } catch (e) { return false; }
                    });
                    // The computed style guards against a more specific rule that keeps the marker.
                    if (type === 'none' && !drawsOwn && window.getComputedStyle(item).listStyleType === 'none') {
                        cloneItems[k].setAttribute('data-oreilly-marker', 'none');
                        // Only entries the publisher styled itself (class rules) copy its layout.
                        if (item.className) cloneItems[k].setAttribute('data-oreilly-box', cachedLayoutOf(item));
                    }
                }
            }

            function sanitizeContent(contentEl) {
                var clone = contentEl.cloneNode(true);
                try {
                    stampComputedAlignment(contentEl, clone);
                } catch (e) {
                    if (typeof console !== 'undefined' && console.warn) {
                        console.warn('stampComputedAlignment failed', e);
                    }
                }
                try {
                    stampHiddenMarkers(contentEl, clone);
                } catch (e) {}
                var bad = clone.querySelectorAll('script, iframe, object, embed');
                for (var i = 0; i < bad.length; i++) {
                    if (bad[i].parentNode) bad[i].parentNode.removeChild(bad[i]);
                }
                var all = clone.querySelectorAll('*');
                for (var j = 0; j < all.length; j++) {
                    var attrs = all[j].attributes;
                    if (!attrs) continue;
                    for (var k = attrs.length - 1; k >= 0; k--) {
                        var name = (attrs[k].name || '').toLowerCase();
                        if (name.indexOf('on') === 0) {
                            all[j].removeAttribute(attrs[k].name);
                        } else if ((name === 'href' || name === 'src') &&
                            /^\s*javascript:/i.test(attrs[k].value || '')) {
                            all[j].removeAttribute(attrs[k].name);
                        }
                    }
                }
                return clone.innerHTML;
            }
    """

    /**
     * Fetches a chapter's raw file from the loaded chapter page and renders it briefly beside the
     * live content, so the publisher's CSS produces the same stamps as a navigated chapter.
     * Reports to reportFetchedChapter with [token] echoed back.
     */
    fun buildFetchChapterScript(chapterUrl: String, apiPath: String, token: Long): String {
        val qUrl = JSONObject.quote(chapterUrl)
        val qPath = JSONObject.quote(apiPath)
        val sanitizerJs = buildSanitizerJs()
        return """
            (function() {
                var token = $token;
                var chapterUrl = $qUrl;
                var status = 0;
                function report(result) {
                    result.token = token;
                    result.url = chapterUrl;
                    result.status = status;
                    if (window.ReaderBridge && window.ReaderBridge.reportFetchedChapter) {
                        window.ReaderBridge.reportFetchedChapter(JSON.stringify(result));
                    }
                }
                $sanitizerJs
                var wanted = new URL($qPath, window.location.origin);
                var contentType = '';
                var finalUrl = '';
                fetch(wanted.href, { credentials: 'include' })
                    .then(function(r) {
                        status = r.status;
                        contentType = (r.headers.get('content-type') || '').toLowerCase();
                        finalUrl = r.url;
                        if (!r.ok) throw new Error('HTTP ' + r.status);
                        if (new URL(finalUrl).pathname !== wanted.pathname) throw new Error('redirected');
                        if (contentType.indexOf('html') === -1) throw new Error('type ' + contentType);
                        return r.text();
                    })
                    .then(function(raw) {
                        var parser = new DOMParser();
                        var doc = null;
                        if (contentType.indexOf('xhtml') !== -1 || /^\s*<\?xml/.test(raw) ||
                            /<html[^>]*xmlns=["']http:\/\/www\.w3\.org\/1999\/xhtml/i.test(raw.slice(0, 1000))) {
                            var xml = parser.parseFromString(raw, 'application/xhtml+xml');
                            if (!xml.getElementsByTagName('parsererror').length) doc = xml;
                        }
                        if (!doc) doc = parser.parseFromString(raw, 'text/html');
                        var content = doc.querySelector('#sbo-rt-content') || doc.querySelector('.sbo-rt-content');
                        var source = content || doc.querySelector('body');
                        var live = document.querySelector('#sbo-rt-content') || document.querySelector('.sbo-rt-content');
                        if (!live || !live.parentNode) {
                            report({ failed: true, retryable: true, error: 'page not rendered' });
                            return;
                        }
                        if (!source) throw new Error('no content');
                        var sheets = [].map.call(doc.querySelectorAll('link[rel~="stylesheet"][href]'), function(l) {
                            return new URL(l.getAttribute('href'), finalUrl).pathname;
                        });
                        // Make it inert before it touches the live page.
                        var bad = source.querySelectorAll('script, iframe, object, embed, style, link, meta, base');
                        for (var i = 0; i < bad.length; i++) {
                            // A diagram's own <style> is part of the picture.
                            if (bad[i].localName === 'style' && bad[i].closest('svg')) continue;
                            bad[i].parentNode.removeChild(bad[i]);
                        }
                        var all = source.querySelectorAll('*');
                        for (var j = 0; j < all.length; j++) {
                            for (var k = all[j].attributes.length - 1; k >= 0; k--) {
                                var attr = all[j].attributes[k];
                                if (attr.name.toLowerCase().indexOf('on') === 0 ||
                                    /^\s*javascript:/i.test(attr.value || '')) {
                                    all[j].removeAttribute(attr.name);
                                }
                            }
                        }
                        // Images are relative to the file that was fetched, not to the chapter page.
                        var images = source.querySelectorAll('img');
                        for (var m = 0; m < images.length; m++) {
                            ['src', 'data-src', 'data-original'].forEach(function(name) {
                                var value = images[m].getAttribute(name);
                                if (value && value.indexOf('data:') !== 0) {
                                    images[m].setAttribute(name, new URL(value, finalUrl).href);
                                }
                            });
                            ['srcset', 'data-srcset'].forEach(function(name) {
                                var set = images[m].getAttribute(name);
                                if (set && set.indexOf('data:') === -1) {
                                    images[m].setAttribute(name, set.split(',').map(function(part) {
                                        var bits = part.trim().split(/\s+/);
                                        if (bits[0]) bits[0] = new URL(bits[0], finalUrl).href;
                                        return bits.join(' ');
                                    }).join(', '));
                                }
                            });
                        }
                        var drawings = source.querySelectorAll('image');
                        for (var d = 0; d < drawings.length; d++) {
                            ['href', 'xlink:href'].forEach(function(name) {
                                var value = drawings[d].getAttribute(name);
                                if (value && value.charAt(0) !== '#' && value.indexOf('data:') !== 0) {
                                    drawings[d].setAttribute(name, new URL(value, finalUrl).href);
                                }
                            });
                        }
                        var probe = document.createElement('div');
                        probe.id = 'sbo-rt-content';
                        probe.className = live.className;
                        probe.style.cssText = 'position:absolute;left:-100000px;top:0;visibility:hidden;width:' +
                            live.clientWidth + 'px';
                        for (var n = 0; n < source.childNodes.length; n++) {
                            probe.appendChild(document.importNode(source.childNodes[n], true));
                        }
                        if (probe.innerHTML.trim().length < 30) throw new Error('empty');
                        var startedAt = Date.now();
                        function stamp() {
                            var loading = [].some.call(document.querySelectorAll('link[rel~="stylesheet"][href]'),
                                function(l) { return !l.sheet && !l.disabled; });
                            if (loading) {
                                // Elapsed time, not polls: a hidden page's timers can be throttled.
                                if (Date.now() - startedAt >= $STYLE_WAIT_MS) {
                                    report({ failed: true, retryable: true, error: 'styles not ready' });
                                    return;
                                }
                                setTimeout(stamp, 100);
                                return;
                            }
                            // The page may have replaced its content while we waited.
                            if (!live.isConnected) {
                                report({ failed: true, retryable: true, error: 'page not rendered' });
                                return;
                            }
                            try {
                                var html;
                                live.parentNode.appendChild(probe);
                                try {
                                    html = sanitizeContent(probe);
                                } finally {
                                    live.parentNode.removeChild(probe);
                                }
                                report({ html: html, sheets: sheets, marked: !!content });
                            } catch (e) {
                                report({ failed: true, error: String(e).slice(0, 200) });
                            }
                        }
                        stamp();
                    })
                    .catch(function(e) {
                        report({ failed: true, error: String((e && e.message) || e).slice(0, 200) });
                    });
            })();
        """.trimIndent()
    }

    /**
     * Attempts in-page SPA soft navigation by clicking a matching link inside the already-loaded
     * O'Reilly WebView page instead of tearing down and reloading via WebView.loadUrl().
     * Returns "CLICKED" if a matching link was found and clicked, or "MISS" otherwise.
     */
    fun buildSpaNavigateScript(targetUrl: String): String {
        val qUrl = JSONObject.quote(targetUrl)
        val extractJs = buildExtractChapterScript()
        return """
            (function() {
                function normPath(u) {
                    try {
                        var parsed = new URL(u, window.location.href);
                        return (parsed.origin + parsed.pathname).replace(/\/+$/, '').toLowerCase();
                    } catch (e) {
                        return '';
                    }
                }
                var targetKey = normPath($qUrl);
                if (!targetKey) return 'MISS';
                var currentKey = normPath(window.location.href);
                if (targetKey === currentKey) return 'MISS';

                var preferred = document.querySelectorAll(
                    '[class*="_prevContainer_"] a, [class*="_nextContainer_"] a, a[rel="prev"], a[rel="next"], .t-prev-chapter, .prev-chapter a, .t-next-chapter, .next-chapter a'
                );
                var match = null;
                for (var i = 0; i < preferred.length; i++) {
                    var href = preferred[i].getAttribute('href');
                    if (href && normPath(href) === targetKey) {
                        match = preferred[i];
                        break;
                    }
                }
                if (!match) return 'MISS';

                if (window.__oreillySpaPoll) {
                    clearInterval(window.__oreillySpaPoll);
                    window.__oreillySpaPoll = null;
                }
                window.__oreillyExtractingUrl = '';

                var oldUrl = window.location.href.split('#')[0];
                var oldEl = document.querySelector('#sbo-rt-content') || document.querySelector('.sbo-rt-content');
                var oldHtml = oldEl ? (oldEl.innerHTML || '') : '';
                var oldSig = oldHtml.length + ':' + oldHtml.slice(0, 120);

                match.click();

                var attempts = 0;
                window.__oreillySpaPoll = setInterval(function() {
                    attempts++;
                    var newUrl = window.location.href.split('#')[0];
                    if (newUrl !== oldUrl) {
                        var el = document.querySelector('#sbo-rt-content') || document.querySelector('.sbo-rt-content');
                        var html = el ? (el.innerHTML || '').trim() : '';
                        var sig = html.length + ':' + html.slice(0, 120);
                        if (html.length >= 30 && sig !== oldSig) {
                            clearInterval(window.__oreillySpaPoll);
                            window.__oreillySpaPoll = null;
                            $extractJs
                            return;
                        }
                    }
                    if (attempts >= 40) {
                        clearInterval(window.__oreillySpaPoll);
                        window.__oreillySpaPoll = null;
                    }
                }, 80);

                return 'CLICKED';
            })();
        """.trimIndent()
    }

    /**
     * Silently prefetches a chapter HTML via fetch() inside the authenticated EZproxy session,
     * parses #sbo-rt-content + prev/next links using DOMParser, and caches it in memory for
     * instant zero-loading chapter flips.
     */
    fun buildPrefetchChapterScript(chapterUrl: String): String {
        val qUrl = JSONObject.quote(chapterUrl)
        return """
            (function() {
                var targetUrl = $qUrl;
                if (!targetUrl) return;
                window.__oreillyPrefetchInFlight = window.__oreillyPrefetchInFlight || {};
                if (window.__oreillyPrefetchInFlight[targetUrl]) return;
                window.__oreillyPrefetchInFlight[targetUrl] = true;

                fetch(targetUrl, { credentials: 'include' })
                    .then(function(r) {
                        if (!r.ok) throw new Error('HTTP ' + r.status);
                        return r.text();
                    })
                    .then(function(rawHtml) {
                        var parser = new DOMParser();
                        var doc = parser.parseFromString(rawHtml, 'text/html');
                        var contentEl = doc.querySelector('#sbo-rt-content') || doc.querySelector('.sbo-rt-content');
                        if (!contentEl || (contentEl.innerHTML || '').trim().length < 20) {
                            delete window.__oreillyPrefetchInFlight[targetUrl];
                            if (window.ReaderBridge && window.ReaderBridge.reportPrefetchedChapter) {
                                window.ReaderBridge.reportPrefetchedChapter(JSON.stringify({ url: targetUrl, failed: true }));
                            }
                            return;
                        }
                        function absUrl(href) {
                            if (!href) return '';
                            try { return new URL(href, targetUrl).href; } catch (e) { return ''; }
                        }
                        var prevEl = doc.querySelector('[class*="_prevContainer_"] a, a[rel="prev"], .t-prev-chapter, .prev-chapter a');
                        var nextEl = doc.querySelector('[class*="_nextContainer_"] a, a[rel="next"], .t-next-chapter, .next-chapter a');
                        var payload = {
                            url: targetUrl,
                            title: (doc.title || '').trim(),
                            html: contentEl.innerHTML,
                            prevUrl: prevEl ? absUrl(prevEl.getAttribute('href')) : '',
                            nextUrl: nextEl ? absUrl(nextEl.getAttribute('href')) : ''
                        };
                        delete window.__oreillyPrefetchInFlight[targetUrl];
                        if (window.ReaderBridge && window.ReaderBridge.reportPrefetchedChapter) {
                            window.ReaderBridge.reportPrefetchedChapter(JSON.stringify(payload));
                        }
                    })
                    .catch(function() {
                        delete window.__oreillyPrefetchInFlight[targetUrl];
                        if (window.ReaderBridge && window.ReaderBridge.reportPrefetchedChapter) {
                            window.ReaderBridge.reportPrefetchedChapter(JSON.stringify({ url: targetUrl, failed: true }));
                        }
                    });
            })();
        """.trimIndent()
    }

    /**
     * Fetches the official structured book Table of Contents (with chapter durations)
     * from O'Reilly's /api/v2/epubs/urn:orm:book:<isbn>/table-of-contents/ endpoint.
     */
    fun buildFetchBookTocScript(bookUrl: String): String {
        val qUrl = JSONObject.quote(bookUrl)
        return """
            (function() {
                try {
                    var target = new URL($qUrl);
                    var m = target.pathname.match(/^(\/library\/view\/[^\/]+\/([^\/]+))(?:\/|$)/i);
                    if (!m) return;
                    var bookPrefix = m[1] + '/';
                    var isbn = m[2];
                    // Also fetch the official full book title from catalog search so History/Continue Reading
                    // never stay stuck on a truncated O'Reilly URL slug (e.g. "Concrete Mathematics A").
                    fetch('/api/v2/search/?query=' + encodeURIComponent(isbn) + '&limit=1', { credentials: 'include' })
                        .then(function(r) { return r.ok ? r.json() : null; })
                        .then(function(d) {
                            var item = d && Array.isArray(d.results) && d.results[0];
                            var fullTitle = item && String(item.title || '').trim();
                            if (fullTitle && window.ReaderBridge && window.ReaderBridge.reportBookTitle) {
                                window.ReaderBridge.reportBookTitle(bookPrefix.toLowerCase(), fullTitle);
                            }
                        })
                        .catch(function() {});
                    var apiUrl = '/api/v2/epubs/urn:orm:book:' + encodeURIComponent(isbn) + '/table-of-contents/';
                    function failed() {
                        if (window.ReaderBridge && window.ReaderBridge.reportBookTocFailed) {
                            window.ReaderBridge.reportBookTocFailed(bookPrefix.toLowerCase());
                        }
                    }
                    fetch(apiUrl, { credentials: 'include' })
                        .then(function(r) {
                            if (!r.ok) throw new Error('HTTP ' + r.status);
                            return r.json();
                        })
                        .then(function(data) {
                            if (!Array.isArray(data)) return failed();
                            ${buildTocFlattenerJs()}
                            var items = __flattenToc(data, target.origin, bookPrefix);
                            if (items.length > 0 && window.ReaderBridge && window.ReaderBridge.reportBookToc) {
                                window.ReaderBridge.reportBookToc(JSON.stringify({
                                    bookKey: bookPrefix.toLowerCase(),
                                    items: items
                                }));
                            } else {
                                failed();
                            }
                        })
                        .catch(failed);
                } catch (e) {}
            })();
        """.trimIndent()
    }

    fun buildResolveBookTitlesScript(targets: List<Pair<String, String>>): String {
        val arr = org.json.JSONArray()
        for ((bookKey, isbn) in targets) {
            if (bookKey.isBlank() || isbn.isBlank()) continue
            arr.put(JSONObject().put("bookKey", bookKey).put("isbn", isbn))
        }
        val qArr = arr.toString()
        return """
            (function() {
                var items = $qArr;
                for (var i = 0; i < items.length; i++) {
                    (function(entry) {
                        fetch('/api/v2/search/?query=' + encodeURIComponent(entry.isbn) + '&limit=1', { credentials: 'include' })
                            .then(function(r) { return r.ok ? r.json() : null; })
                            .then(function(d) {
                                var hit = d && Array.isArray(d.results) && d.results[0];
                                var fullTitle = hit && String(hit.title || '').trim();
                                if (fullTitle && window.ReaderBridge && window.ReaderBridge.reportBookTitle) {
                                    window.ReaderBridge.reportBookTitle(entry.bookKey, fullTitle);
                                }
                            })
                            .catch(function() {});
                    })(items[i]);
                }
            })();
        """.trimIndent()
    }

    /**
     * Fetches structured JSON search results via O'Reilly's /api/v2/search/ inside the
     * authenticated EZproxy WebView session, supporting format filters, sorting, and pagination.
     */
    fun buildFetchSearchScript(query: String): String =
        buildFetchSearchScript(SearchRequest(query = query))

    fun buildFetchSearchScript(request: SearchRequest): String {
        val q = JSONObject.quote(request.query.trim())
        val apiPath = SearchHelper.buildApiPath(request) { value ->
            URLEncoder.encode(value, Charsets.UTF_8.name())
        }
        val qPath = JSONObject.quote(apiPath)
        val qFormat = JSONObject.quote(request.format.key)
        val qSort = JSONObject.quote(request.sort.key)
        val page = request.page.coerceAtLeast(0)
        val limit = request.limit.coerceIn(1, 50)
        return """
            (function() {
                var query = $q;
                var url = $qPath;
                var reqPage = $page;
                var reqLimit = $limit;
                var reqFormat = $qFormat;
                var reqSort = $qSort;
                fetch(url, { credentials: 'include' })
                    .then(function(r) {
                        if (!r.ok) throw new Error('HTTP ' + r.status);
                        return r.json();
                    })
                    .then(function(data) {
                        var rawResults = (data && Array.isArray(data.results)) ? data.results : [];
                        var total = (data && typeof data.total === 'number') ? data.total : rawResults.length;
                        var items = rawResults.map(function(x) {
                            var webUrl = x.web_url || '';
                            try { webUrl = new URL(webUrl, window.location.origin).href; } catch (e) {}
                            var rawPub = Array.isArray(x.publishers) ? x.publishers : (x.publishers ? [x.publishers] : []);
                            var pubNames = rawPub.map(function(p) {
                                return (typeof p === 'string') ? p : (p && p.name ? p.name : '');
                            }).filter(Boolean).join(', ');
                            return {
                                title: x.title || 'Untitled',
                                authors: Array.isArray(x.authors) ? x.authors.join(', ') : (x.authors || ''),
                                format: String(x.format || 'book').toLowerCase(),
                                publisher: pubNames,
                                issued: String(x.issued || x.date_added || ''),
                                description: String(x.description || ''),
                                durationSeconds: Number(x.duration_seconds || x.duration || 0) || 0,
                                virtualPages: Number(x.virtual_pages || 0) || 0,
                                coverUrl: String(x.cover_url || x.cover || ''),
                                url: webUrl
                            };
                        });
                        var hasMore = ((reqPage + 1) * reqLimit) < total && rawResults.length > 0;
                        if (window.ReaderBridge && window.ReaderBridge.reportSearchResults) {
                            window.ReaderBridge.reportSearchResults(JSON.stringify({
                                ok: true,
                                query: query,
                                format: reqFormat,
                                sort: reqSort,
                                page: reqPage,
                                total: total,
                                hasMore: hasMore,
                                append: reqPage > 0,
                                items: items
                            }));
                        }
                    })
                    .catch(function(err) {
                        if (window.ReaderBridge && window.ReaderBridge.reportSearchResults) {
                            window.ReaderBridge.reportSearchResults(JSON.stringify({
                                ok: false,
                                query: query,
                                format: reqFormat,
                                sort: reqSort,
                                page: reqPage,
                                total: 0,
                                hasMore: false,
                                append: reqPage > 0,
                                error: String(err),
                                items: []
                            }));
                        }
                    });
            })();
        """.trimIndent()
    }

    fun buildAppendChapterScript(url: String, title: String, bodyHtml: String): String {
        val qUrl = JSONObject.quote(url)
        val qTitle = JSONObject.quote(title)
        val qHtml = JSONObject.quote(bodyHtml)
        return """
            (function() {
                if (window.__oreillyAppendChapter) {
                    window.__oreillyAppendChapter($qUrl, $qTitle, $qHtml);
                }
            })();
        """.trimIndent()
    }

    fun buildPrependChapterScript(url: String, title: String, bodyHtml: String): String {
        val qUrl = JSONObject.quote(url)
        val qTitle = JSONObject.quote(title)
        val qHtml = JSONObject.quote(bodyHtml)
        return """
            (function() {
                if (window.__oreillyPrependChapter) {
                    window.__oreillyPrependChapter($qUrl, $qTitle, $qHtml);
                }
            })();
        """.trimIndent()
    }

    fun buildSetChapterLoadingScript(direction: String, isLoading: Boolean): String {
        val qDir = JSONObject.quote(direction)
        return """
            (function() {
                if (window.__oreillySetChapterLoading) {
                    window.__oreillySetChapterLoading($qDir, $isLoading);
                }
            })();
        """.trimIndent()
    }

    /**
     * Builds a clean, standalone local HTML document for the custom Native Reader WebView.
     * Contains ZERO O'Reilly web chrome — only chapter content styled by user preferences.
     */
    fun buildNativeChapterDocument(
        title: String,
        bodyHtml: String,
        sourceUrl: String,
        prefs: ReaderPreferences,
        isNightUi: Boolean = false
    ): String {
        val css = buildReaderCss(prefs, isNightUi)
        val qSource = JSONObject.quote(sourceUrl)
        val safeTitle = title
            .replace("&", "&amp;")
            .replace("<", "&lt;")
            .replace(">", "&gt;")
        val safeAttrUrl = sourceUrl.substringBefore("#")
            .replace("&", "&amp;")
            .replace("\"", "&quot;")
        val safeAttrTitle = title
            .replace("&", "&amp;")
            .replace("\"", "&quot;")
        return """
            <!DOCTYPE html>
            <html>
            <head>
                <meta charset="utf-8" />
                <meta name="viewport" content="width=device-width, initial-scale=1.0, maximum-scale=3.0" />
                <title>$safeTitle</title>
                <style id="oreilly-wrapper-reader-style">
                    html, body {
                        margin: 0;
                        padding: 0;
                        word-wrap: break-word;
                        overflow-wrap: break-word;
                        -webkit-font-smoothing: antialiased;
                    }
                    #sbo-rt-content {
                        max-width: 780px;
                        margin: 0 auto;
                        padding-top: 20px;
                        padding-bottom: 100px;
                    }
                    #sbo-rt-content img, #sbo-rt-content svg {
                        max-width: 100% !important;
                        height: auto !important;
                        cursor: zoom-in;
                    }
                    #oreilly-img-lightbox {
                        display: none;
                        position: fixed;
                        inset: 0;
                        z-index: 99999;
                        background: rgba(0, 0, 0, 0.94);
                        align-items: center;
                        justify-content: center;
                        overflow: auto;
                        padding: 16px;
                        box-sizing: border-box;
                    }
                    #oreilly-img-lightbox.open {
                        display: flex;
                    }
                    #oreilly-img-lightbox-inner {
                        max-width: 100%;
                        max-height: 100%;
                        display: flex;
                        align-items: center;
                        justify-content: center;
                    }
                    #oreilly-img-lightbox img {
                        max-width: 100%;
                        max-height: 92vh;
                        object-fit: contain;
                        background: #FFFFFF;
                        border-radius: 6px;
                        transition: transform 0.2s ease;
                        transform-origin: center center;
                    }
                    #oreilly-img-lightbox img.zoomed {
                        transform: scale(2.2);
                        cursor: zoom-out;
                    }
                    #oreilly-img-lightbox-close {
                        position: fixed;
                        top: 16px;
                        right: 16px;
                        z-index: 100000;
                        width: 40px;
                        height: 40px;
                        border-radius: 50%;
                        border: none;
                        background: rgba(255, 255, 255, 0.2);
                        color: #FFFFFF;
                        font-size: 24px;
                        line-height: 40px;
                        text-align: center;
                        cursor: pointer;
                    }
                    #oreilly-img-lightbox-caption {
                        position: fixed;
                        bottom: 16px;
                        left: 16px;
                        right: 16px;
                        color: rgba(255, 255, 255, 0.85);
                        font-size: 13px;
                        text-align: center;
                        pointer-events: none;
                    }
                    #sbo-rt-content pre {
                        padding: 12px;
                        border-radius: 8px;
                        overflow-x: auto;
                        font-size: 0.88em;
                        line-height: 1.45;
                    }
                    #sbo-rt-content table {
                        display: block;
                        overflow-x: auto;
                        border-collapse: collapse;
                        max-width: 100%;
                    }
                    #sbo-rt-content th, #sbo-rt-content td {
                        padding: 6px 8px;
                        border: 1px solid rgba(128,128,128,0.3);
                    }
                    .oreilly-chapter-divider {
                        margin: 44px 0 28px 0;
                        padding: 16px 0 8px 0;
                        border-top: 1px solid rgba(128,128,128,0.35);
                        text-align: center;
                        font-size: 0.78em;
                        letter-spacing: 0.08em;
                        text-transform: uppercase;
                        opacity: 0.65;
                    }
                    .oreilly-chapter-status {
                        display: none;
                        text-align: center;
                        padding: 20px 12px;
                        font-size: 0.85em;
                        opacity: 0.65;
                    }
                    .oreilly-chapter-status.visible {
                        display: block;
                    }
                    $css
                </style>
            </head>
            <body>
                <main id="sbo-rt-content">
                    <div id="oreilly-prev-status" class="oreilly-chapter-status">Loading previous chapter…</div>
                    <div id="oreilly-chapters-container">
                        <section class="oreilly-chapter" data-chapter-url="$safeAttrUrl" data-chapter-title="$safeAttrTitle">$bodyHtml</section>
                    </div>
                    <div id="oreilly-next-status" class="oreilly-chapter-status">Loading next chapter…</div>
                </main>
                <div id="oreilly-img-lightbox" role="dialog" aria-modal="true" aria-label="Expanded image">
                    <button id="oreilly-img-lightbox-close" type="button" aria-label="Close">&times;</button>
                    <div id="oreilly-img-lightbox-inner"></div>
                    <div id="oreilly-img-lightbox-caption">Tap image to zoom &bull; Tap outside to close</div>
                </div>
                <script>
                    (function() {
                        var sourceUrl = $qSource;
                        var container = document.getElementById('oreilly-chapters-container');
                        var prevStatus = document.getElementById('oreilly-prev-status');
                        var nextStatus = document.getElementById('oreilly-next-status');
                        var timer = null;
                        var lastReportedChapterUrl = sourceUrl.split('#')[0];
                        var hasUserScrolled = false;
                        var lastScrollTop = 0;
                        var pendingNext = false;
                        var pendingPrev = false;
                        var lastNextRequestAt = 0;
                        var lastPrevRequestAt = 0;
                        var loadedChapters = {};
                        loadedChapters[lastReportedChapterUrl] = true;

                        function normUrl(u) {
                            return (u || '').split('#')[0];
                        }

                        function markUserScroll() {
                            hasUserScrolled = true;
                            window.__oreillyIgnoreScrollRestore = true;
                        }
                        window.addEventListener('touchmove', markUserScroll, { passive: true });
                        window.addEventListener('wheel', markUserScroll, { passive: true });

                        function getChapterSections() {
                            return container ? container.querySelectorAll('section.oreilly-chapter') : [];
                        }

                        function setLoading(dir, isLoading) {
                            var el = dir === 'prev' ? prevStatus : nextStatus;
                            if (el) {
                                if (isLoading) el.classList.add('visible');
                                else el.classList.remove('visible');
                            }
                            if (!isLoading) {
                                if (dir === 'prev') pendingPrev = false;
                                else pendingNext = false;
                            }
                        }
                        window.__oreillySetChapterLoading = setLoading;

                        function extractHeading(html, fallback) {
                            try {
                                var tmp = document.createElement('div');
                                tmp.innerHTML = html || '';
                                var h = tmp.querySelector('h1, h2');
                                var t = h ? (h.textContent || '').replace(/\s+/g, ' ').trim() : '';
                                if (t) return t.slice(0, 90);
                            } catch (e) {}
                            return fallback || 'Next Chapter';
                        }

                        function makeDivider(title) {
                            var div = document.createElement('div');
                            div.className = 'oreilly-chapter-divider';
                            div.textContent = title || 'Next Chapter';
                            return div;
                        }

                        window.__oreillyAppendChapter = function(url, title, html) {
                            pendingNext = false;
                            setLoading('next', false);
                            var key = normUrl(url);
                            if (!container || !key || loadedChapters[key]) return;
                            loadedChapters[key] = true;

                            var section = document.createElement('section');
                            section.className = 'oreilly-chapter';
                            section.setAttribute('data-chapter-url', key);
                            section.setAttribute('data-chapter-title', title || '');
                            section.innerHTML = html || '';

                            container.appendChild(makeDivider(extractHeading(html, title)));
                            container.appendChild(section);
                        };

                        window.__oreillyPrependChapter = function(url, title, html) {
                            pendingPrev = false;
                            setLoading('prev', false);
                            var key = normUrl(url);
                            if (!container || !key || loadedChapters[key]) return;
                            loadedChapters[key] = true;

                            var oldHeight = Math.max(document.documentElement.scrollHeight || 0, document.body ? document.body.scrollHeight : 0);
                            var section = document.createElement('section');
                            section.className = 'oreilly-chapter';
                            section.setAttribute('data-chapter-url', key);
                            section.setAttribute('data-chapter-title', title || '');
                            section.innerHTML = html || '';

                            var currentTitleEl = container.firstElementChild;
                            var currentTitle = currentTitleEl ? (currentTitleEl.getAttribute('data-chapter-title') || '') : '';
                            var divider = makeDivider(currentTitle || 'Next Chapter');

                            container.insertBefore(divider, container.firstChild);
                            container.insertBefore(section, container.firstChild);

                            var newHeight = Math.max(document.documentElement.scrollHeight || 0, document.body ? document.body.scrollHeight : 0);
                            var delta = newHeight - oldHeight;
                            if (delta > 0) {
                                window.scrollBy(0, delta);
                            }

                            // Compensate for late-loading images in the prepended chapter so
                            // the line you are reading stays anchored in place.
                            var trackedHeight = newHeight;
                            var compensateDeadline = Date.now() + 4000;
                            var imgs = section.querySelectorAll('img');
                            for (var i = 0; i < imgs.length; i++) {
                                if (!imgs[i].complete) {
                                    imgs[i].addEventListener('load', function() {
                                        if (Date.now() > compensateDeadline) return;
                                        var h = Math.max(document.documentElement.scrollHeight || 0, document.body ? document.body.scrollHeight : 0);
                                        var d = h - trackedHeight;
                                        if (d > 0) {
                                            trackedHeight = h;
                                            window.scrollBy(0, d);
                                        }
                                    }, { once: true });
                                }
                            }
                        };

                        function computeActiveChapter() {
                            var sections = getChapterSections();
                            if (!sections || sections.length === 0) {
                                return { url: sourceUrl, title: document.title || '', pct: 0 };
                            }
                            var vh = window.innerHeight || document.documentElement.clientHeight || 1;
                            var anchorY = vh * 0.35;
                            var active = sections[0];
                            for (var i = 0; i < sections.length; i++) {
                                var r = sections[i].getBoundingClientRect();
                                if (r.top <= anchorY && r.bottom > 60) {
                                    active = sections[i];
                                } else if (r.top > anchorY) {
                                    break;
                                }
                            }
                            var rect = active.getBoundingClientRect();
                            var sectionH = Math.max(1, rect.height - vh * 0.65);
                            var scrolledInSection = Math.max(0, -rect.top);
                            var pct = Math.min(100, Math.max(0, Math.round((scrolledInSection / sectionH) * 100)));
                            return {
                                url: active.getAttribute('data-chapter-url') || sourceUrl,
                                title: active.getAttribute('data-chapter-title') || '',
                                pct: pct
                            };
                        }

                        function checkContinuousBoundaries() {
                            if (!window.ReaderBridge) return;
                            if (!hasUserScrolled) return;
                            if (window.__oreillyIgnoreBoundariesUntil && Date.now() < window.__oreillyIgnoreBoundariesUntil) return;
                            var sections = getChapterSections();
                            if (!sections || sections.length === 0) return;

                            var doc = document.documentElement;
                            var body = document.body;
                            var scrollTop = window.pageYOffset || doc.scrollTop || (body ? body.scrollTop : 0) || 0;
                            var scrollHeight = Math.max(doc.scrollHeight || 0, body ? body.scrollHeight : 0);
                            var clientHeight = window.innerHeight || doc.clientHeight || 1;
                            var distanceFromBottom = scrollHeight - (scrollTop + clientHeight);
                            var scrollingDown = scrollTop > lastScrollTop;
                            var scrollingUp = scrollTop < lastScrollTop;
                            lastScrollTop = scrollTop;
                            var now = Date.now();

                            if (scrollingDown && distanceFromBottom < 500 && !pendingNext && (now - lastNextRequestAt > 1800)) {
                                var lastSec = sections[sections.length - 1];
                                var lastUrl = lastSec ? (lastSec.getAttribute('data-chapter-url') || '') : '';
                                if (lastUrl && window.ReaderBridge.requestNextChapter) {
                                    pendingNext = true;
                                    lastNextRequestAt = now;
                                    window.ReaderBridge.requestNextChapter(lastUrl);
                                }
                            }

                            if (hasUserScrolled && scrollingUp && scrollTop < 120 && !pendingPrev && (now - lastPrevRequestAt > 1800)) {
                                var firstSec = sections[0];
                                var firstUrl = firstSec ? (firstSec.getAttribute('data-chapter-url') || '') : '';
                                if (firstUrl && window.ReaderBridge.requestPrevChapter) {
                                    pendingPrev = true;
                                    lastPrevRequestAt = now;
                                    window.ReaderBridge.requestPrevChapter(firstUrl);
                                }
                            }
                        }

                        function sendProgress() {
                            var active = computeActiveChapter();
                            if (active.url !== lastReportedChapterUrl) {
                                lastReportedChapterUrl = active.url;
                                if (window.ReaderBridge && window.ReaderBridge.reportActiveChapter) {
                                    window.ReaderBridge.reportActiveChapter(active.url, active.title, active.pct);
                                }
                            } else if (window.ReaderBridge && window.ReaderBridge.reportScroll) {
                                window.ReaderBridge.reportScroll(active.url, active.pct);
                            }
                            checkContinuousBoundaries();
                        }
                        window.addEventListener('scroll', function() {
                            checkContinuousBoundaries();
                            if (timer) clearTimeout(timer);
                            timer = setTimeout(sendProgress, 220);
                        }, { passive: true });
                        window.addEventListener('hashchange', function() {
                            window.__oreillyIgnoreScrollRestore = true;
                        });
                        function isSameChapterUrl(urlA, urlB) {
                            try {
                                var a = new URL(urlA);
                                var b = new URL(urlB);
                                return a.origin === b.origin && a.pathname === b.pathname && a.search === b.search;
                            } catch (e) {
                                return normUrl(urlA) === normUrl(urlB);
                            }
                        }
                        function scrollToHashFragment(hash, scopeEl) {
                            var raw = (hash || '').replace(/^#/, '');
                            if (!raw) return false;
                            var id = raw;
                            try { id = decodeURIComponent(raw); } catch (e) {}
                            var el = null;
                            if (scopeEl && scopeEl.querySelector) {
                                try {
                                    var esc = window.CSS && CSS.escape ? CSS.escape(id) : id.replace(/["\\]/g, '\\$&');
                                    el = scopeEl.querySelector('#' + esc + ', [name="' + esc + '"]');
                                } catch (e) {}
                            }
                            if (!el) el = document.getElementById(id) || document.getElementById(raw);
                            if (!el) {
                                var named = document.getElementsByName(id);
                                if (named && named.length > 0) el = named[0];
                            }
                            if (el && el.scrollIntoView) {
                                window.__oreillyIgnoreScrollRestore = true;
                                el.scrollIntoView({ behavior: 'auto', block: 'start' });
                                return true;
                            }
                            return false;
                        }
                        document.addEventListener('click', function(e) {
                            var img = e.target.closest ? e.target.closest('#sbo-rt-content img') : null;
                            if (img && !e.target.closest('#oreilly-img-lightbox')) {
                                var src = img.currentSrc || img.src || '';
                                if (!src) return;
                                // Skip tiny inline icons/bullets.
                                if (img.naturalWidth > 0 && img.naturalWidth < 60 && img.naturalHeight < 60) return;
                                e.preventDefault();
                                e.stopPropagation();
                                openLightbox(src, img.alt || '');
                                return;
                            }
                            var a = e.target.closest ? e.target.closest('a[href]') : null;
                            if (!a) return;
                            var scopeChapter = a.closest ? a.closest('section.oreilly-chapter') : null;
                            var chapterBaseUrl = scopeChapter ? (scopeChapter.getAttribute('data-chapter-url') || sourceUrl) : sourceUrl;
                            var href = a.getAttribute('href') || '';
                            if (href.startsWith('#')) {
                                window.__oreillyIgnoreScrollRestore = true;
                                if (scrollToHashFragment(href, scopeChapter)) {
                                    e.preventDefault();
                                }
                                return;
                            }
                            if (a.href && a.href.indexOf('#') !== -1 && isSameChapterUrl(a.href, chapterBaseUrl)) {
                                var frag = a.href.substring(a.href.indexOf('#') + 1);
                                window.__oreillyIgnoreScrollRestore = true;
                                if (scrollToHashFragment(frag, scopeChapter)) {
                                    e.preventDefault();
                                    return;
                                }
                            }
                            e.preventDefault();
                            if (window.ReaderBridge && window.ReaderBridge.openLink) {
                                window.ReaderBridge.openLink(a.href);
                            }
                        });

                        var lightbox = document.getElementById('oreilly-img-lightbox');
                        var lbInner = document.getElementById('oreilly-img-lightbox-inner');
                        var lbClose = document.getElementById('oreilly-img-lightbox-close');
                        var lbCaption = document.getElementById('oreilly-img-lightbox-caption');

                        function openLightbox(src, alt) {
                            if (!lightbox || !lbInner) return;
                            lbInner.innerHTML = '';
                            var big = document.createElement('img');
                            big.src = src;
                            big.alt = alt || '';
                            big.addEventListener('click', function(ev) {
                                ev.stopPropagation();
                                big.classList.toggle('zoomed');
                            });
                            lbInner.appendChild(big);
                            if (lbCaption) {
                                lbCaption.textContent = alt ? (alt + ' — Tap image to zoom') : 'Tap image to zoom • Tap outside to close';
                            }
                            lightbox.classList.add('open');
                        }

                        function closeLightbox() {
                            if (!lightbox || !lbInner) return;
                            lightbox.classList.remove('open');
                            lbInner.innerHTML = '';
                        }

                        if (lbClose) lbClose.addEventListener('click', closeLightbox);
                        if (lightbox) {
                            lightbox.addEventListener('click', function(ev) {
                                if (ev.target === lightbox || ev.target === lbInner) {
                                    closeLightbox();
                                }
                            });
                        }
                    })();
                </script>
            </body>
            </html>
        """.trimIndent()
    }

    /**
     * Fills and submits the user's configured library login form.
     * Automatically pauses if a CAPTCHA or 2FA/OTP prompt is detected so the user can complete it.
     */
    fun buildAutoLoginScript(
        username: String,
        password: String,
        userSelector: String,
        passSelector: String,
        submitSelector: String
    ): String {
        val qUser = JSONObject.quote(username)
        val qPass = JSONObject.quote(password)
        val qUserSel = JSONObject.quote(userSelector)
        val qPassSel = JSONObject.quote(passSelector)
        val qSubmitSel = JSONObject.quote(submitSelector)
        return """
            (function() {
                try {
                    function notify(status) {
                        if (window.ReaderBridge && window.ReaderBridge.reportAutoLoginStatus) {
                            window.ReaderBridge.reportAutoLoginStatus(status);
                        }
                    }

                    // Halt immediately if CAPTCHA or bot verification is present.
                    var captchaSelectors = [
                        'iframe[src*="recaptcha" i]',
                        'iframe[src*="hcaptcha" i]',
                        'iframe[src*="turnstile" i]',
                        '.g-recaptcha',
                        '.h-captcha',
                        '.cf-turnstile'
                    ];
                    for (var c = 0; c < captchaSelectors.length; c++) {
                        if (document.querySelector(captchaSelectors[c])) {
                            notify('captcha');
                            return;
                        }
                    }

                    // Halt if page looks like an OTP / MFA step.
                    var otpEl = document.querySelector('input[autocomplete="one-time-code"], input[name*="otp" i], input[name*="mfa" i], input[name*="totp" i]');
                    if (otpEl && otpEl.offsetParent !== null) {
                        notify('mfa');
                        return;
                    }

                    function setInputValue(el, value) {
                        var proto = Object.getPrototypeOf(el);
                        var setter = Object.getOwnPropertyDescriptor(proto, 'value');
                        if (setter && setter.set) {
                            setter.set.call(el, value);
                        } else {
                            el.value = value;
                        }
                        el.dispatchEvent(new Event('input', { bubbles: true }));
                        el.dispatchEvent(new Event('change', { bubbles: true }));
                    }

                    function findFirstVisible(selectors) {
                        for (var i = 0; i < selectors.length; i++) {
                            var s = selectors[i];
                            if (!s) continue;
                            var list = document.querySelectorAll(s);
                            for (var j = 0; j < list.length; j++) {
                                var el = list[j];
                                if (el && el.offsetParent !== null && !el.disabled) {
                                    return el;
                                }
                            }
                        }
                        return null;
                    }

                    var userField = findFirstVisible([
                        $qUserSel,
                        'input[name="name"]',
                        'input#name',
                        'input[data-test-id="login-username"]',
                        'input[name*="user" i]',
                        'input[name*="card" i]',
                        'input[name*="barcode" i]',
                        'input[name*="patron" i]',
                        'input[name*="login" i]',
                        'input[name*="email" i]',
                        'input[type="email"]',
                        'input[id*="user" i]',
                        'input[id*="card" i]',
                        'input[id*="barcode" i]',
                        'input[type="text"]'
                    ]);

                    var passField = findFirstVisible([
                        $qPassSel,
                        'input[name="user_pin"]',
                        'input#user_pin',
                        'input[data-test-id="login-pin"]',
                        'input[type="password"]',
                        'input[name*="pin" i]',
                        'input[name*="pass" i]',
                        'input[id*="pin" i]',
                        'input[id*="pass" i]'
                    ]);

                    if (!userField || !passField) {
                        notify('no_form');
                        return;
                    }

                    if (userField.dataset.oreillyAutoFilled === '1') {
                        return;
                    }
                    userField.dataset.oreillyAutoFilled = '1';

                    setInputValue(userField, $qUser);
                    setInputValue(passField, $qPass);

                    var submitBtn = findFirstVisible([
                        $qSubmitSel,
                        'input[name="commit"]',
                        'button[type="submit"]',
                        'input[type="submit"]',
                        'button[id*="submit" i]',
                        'button[id*="login" i]',
                        'button[name*="login" i]'
                    ]);

                    setTimeout(function() {
                        notify('submitted');
                        if (submitBtn) {
                            submitBtn.click();
                        } else if (passField.form) {
                            passField.form.submit();
                        }
                    }, 350);
                } catch (e) {
                    if (window.ReaderBridge && window.ReaderBridge.reportAutoLoginStatus) {
                        window.ReaderBridge.reportAutoLoginStatus('error');
                    }
                }
            })();
        """.trimIndent()
    }

    private fun buildReaderCss(prefs: ReaderPreferences, isNightUi: Boolean = false): String {
        val sb = StringBuilder()

        val themeBg: String
        val themeFg: String
        val themeMuted: String
        val themeLink: String
        val themeCodeBg: String
        val themeBorder: String

        val effectiveTheme = if (prefs.readerTheme == ReaderTheme.SITE) {
            if (isNightUi) ReaderTheme.DARK else ReaderTheme.LIGHT
        } else {
            prefs.readerTheme
        }

        when (effectiveTheme) {
            ReaderTheme.SITE -> {
                themeBg = ""
                themeFg = ""
                themeMuted = ""
                themeLink = ""
                themeCodeBg = ""
                themeBorder = ""
            }
            ReaderTheme.LIGHT -> {
                themeBg = "#FFFFFF"
                themeFg = "#1A1A1A"
                themeMuted = "#555555"
                themeLink = "#B50026"
                themeCodeBg = "#F4F5F7"
                themeBorder = "#E0E0E0"
            }
            ReaderTheme.SEPIA -> {
                themeBg = "#F4ECD8"
                themeFg = "#3B2F23"
                themeMuted = "#6A5B47"
                themeLink = "#8F3D1E"
                themeCodeBg = "#E9DFC5"
                themeBorder = "#D8CCB0"
            }
            ReaderTheme.DARK -> {
                themeBg = "#121212"
                themeFg = "#E4E4E4"
                themeMuted = "#A8A8A8"
                themeLink = "#FF6B81"
                themeCodeBg = "#1F1F24"
                themeBorder = "#2E2E34"
            }
        }

        if (themeBg.isNotEmpty()) {
            sb.append(
                """
                html, body {
                    background-color: $themeBg !important;
                    color: $themeFg !important;
                }
                main, article, section, #sbo-rt-content, .sbo-rt-content, [data-testid="reader-content"], .content-body {
                    background-color: $themeBg !important;
                    color: $themeFg !important;
                }
                #sbo-rt-content p, #sbo-rt-content li, #sbo-rt-content h1, #sbo-rt-content h2,
                #sbo-rt-content h3, #sbo-rt-content h4, #sbo-rt-content h5, #sbo-rt-content h6,
                #sbo-rt-content blockquote, #sbo-rt-content td, #sbo-rt-content th,
                article p, article li, article h1, article h2, article h3, article h4 {
                    color: $themeFg !important;
                }
                #sbo-rt-content a, article a, main a {
                    color: $themeLink !important;
                }
                #sbo-rt-content pre, #sbo-rt-content code, article pre, article code {
                    background-color: $themeCodeBg !important;
                    color: $themeFg !important;
                    border-color: $themeBorder !important;
                }
                #sbo-rt-content blockquote, article blockquote {
                    border-left-color: $themeBorder !important;
                    color: $themeMuted !important;
                }
                #sbo-rt-content table, #sbo-rt-content th, #sbo-rt-content td {
                    border-color: $themeBorder !important;
                }
                """.trimIndent()
            )
            sb.append('\n')
        }

        // Typography adjustments apply mainly to reading containers so UI chrome stays usable.
        val fontSizeScale = prefs.fontSizePercent
        val lineHeight = prefs.lineHeightPercent / 100.0
        val marginPx = prefs.sideMarginPx
        val fontFamilyRule = if (prefs.readerFont != ReaderFont.DEFAULT) {
            "font-family: ${prefs.readerFont.cssFamily} !important;"
        } else {
            ""
        }

        sb.append(
            """
            #sbo-rt-content, .sbo-rt-content, [data-testid="reader-content"], article {
                font-size: ${fontSizeScale}% !important;
                line-height: $lineHeight !important;
                padding-left: ${marginPx}px !important;
                padding-right: ${marginPx}px !important;
                box-sizing: border-box !important;
                $fontFamilyRule
            }
            #sbo-rt-content p, #sbo-rt-content li, #sbo-rt-content div,
            .sbo-rt-content p, .sbo-rt-content li,
            article p, article li {
                line-height: $lineHeight !important;
                $fontFamilyRule
            }
            #sbo-rt-content pre, #sbo-rt-content code,
            .sbo-rt-content pre, .sbo-rt-content code,
            article pre, article code {
                font-family: 'JetBrains Mono', 'Fira Code', Menlo, Consolas, monospace !important;
                overflow-x: auto !important;
                max-width: 100% !important;
            }
            #sbo-rt-content img, article img, main img {
                max-width: 100% !important;
                height: auto !important;
            }
            """.trimIndent()
        )
        sb.append('\n')

        if (prefs.hideClutter) {
            sb.append(
                """
                #onetrust-consent-sdk,
                .onetrust-pc-dark-filter,
                [class*="cookie-banner" i],
                [id*="cookie-banner" i],
                [class*="promo-banner" i],
                [data-testid*="promo" i],
                [data-testid*="app-banner" i],
                [data-testid*="upsell" i],
                .orm-Banner,
                footer[role="contentinfo"] {
                    display: none !important;
                }
                /* Reduce bottom overlap with floating chapter pill */
                #sbo-rt-content, .sbo-rt-content, article {
                    padding-bottom: 72px !important;
                }
                """.trimIndent()
            )
            sb.append('\n')
        }

        return sb.toString()
    }
}
