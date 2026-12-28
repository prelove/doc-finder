/**
 * Markdown preview shared by index.html, preview.html and share.html.
 *
 * Everything is loaded from /web/vendor, so it also works offline. Mermaid is large and is only
 * requested when a document contains a diagram.
 *
 * Files are untrusted and run on the same origin as the API: the generated HTML is always
 * sanitized before it enters the page, and Mermaid stays in strict mode.
 */
(function() {
  'use strict';

  var MARKED = '/web/vendor/marked/marked.umd.js';
  var PURIFY = '/web/vendor/dompurify/purify.min.js';
  var MERMAID = '/web/vendor/mermaid/mermaid.min.js';

  var scripts = {};
  var diagramId = 0;
  var activeViews = [];

  function loadScript(url) {
    if (!scripts[url]) {
      scripts[url] = new Promise(function(resolve, reject) {
        var s = document.createElement('script');
        s.src = url;
        s.onload = resolve;
        s.onerror = function() {
          delete scripts[url]; // allow a retry on the next preview
          s.remove();
          reject(new Error('Could not load ' + url));
        };
        document.head.appendChild(s);
      });
    }
    return scripts[url];
  }

  function isMarkdown(ext) {
    return ext === 'md' || ext === 'markdown';
  }

  // ── Source preparation ─────────────────────────────────────────────────────

  /** Splits YAML front matter off, which Markdown would show as a rule and a heading. */
  function splitFrontMatter(text) {
    var m = /^---[ \t]*\r?\n([\s\S]*?)\r?\n---[ \t]*(?:\r?\n|$)/.exec(text);
    if (!m || !/^[\w-]+[ \t]*:/m.test(m[1])) return { meta: '', body: text };
    return { meta: m[1], body: text.slice(m[0].length) };
  }

  /** Azure DevOps style ":::mermaid" … ":::" blocks. */
  var colonMermaid = {
    name: 'colonMermaid',
    level: 'block',
    start: function(src) {
      var m = /^ {0,3}:::[ \t]*mermaid/im.exec(src);
      return m ? m.index : undefined;
    },
    tokenizer: function(src) {
      var m = /^ {0,3}:::[ \t]*mermaid[ \t]*\r?\n([\s\S]*?)\r?\n {0,3}:::[ \t]*(?:\r?\n|$)/i.exec(src);
      return m ? { type: 'code', raw: m[0], lang: 'mermaid', text: m[1] } : undefined;
    }
  };

  var parser = null;
  function toHtml(text) {
    if (!parser) {
      parser = new window.marked.Marked({ gfm: true });
      parser.use({ extensions: [colonMermaid] });
    }
    return parser.parse(text);
  }

  // ── Links and images ───────────────────────────────────────────────────────

  /** Resolves a relative reference against the document's folder on the server. */
  function resolvePath(documentPath, reference) {
    var ref = reference.replace(/[?#].*$/, '');
    try { ref = decodeURIComponent(ref); } catch (e) { /* a literal % in the name */ }
    if (!ref) return null;
    if (/^(?:[a-z]:)?[\\/]/i.test(ref)) return ref;
    var separator = documentPath.indexOf('\\') >= 0 ? '\\' : '/';
    var parts = documentPath.split(/[\\/]/);
    parts.pop();
    ref.split(/[\\/]/).forEach(function(part) {
      if (part === '..') parts.pop();
      else if (part && part !== '.') parts.push(part);
    });
    return parts.join(separator);
  }

  function hasScheme(url) {
    return /^(?:[a-z][a-z0-9+.-]+:|\/\/)/i.test(url);
  }

  function rewriteReferences(fragment, documentPath) {
    fragment.querySelectorAll('img').forEach(function(img) {
      var src = img.getAttribute('src') || '';
      if (hasScheme(src)) return;
      var target = documentPath && resolvePath(documentPath, src);
      if (target) img.src = '/api/file?path=' + encodeURIComponent(target);
      else img.replaceWith('[' + (img.alt || src) + ']');
    });
    fragment.querySelectorAll('a[href]').forEach(function(a) {
      var href = a.getAttribute('href');
      if (href.charAt(0) === '#') return;
      if (!hasScheme(href)) {
        var target = documentPath && resolvePath(documentPath, href);
        if (!target) { a.removeAttribute('href'); return; }
        a.href = '/preview?path=' + encodeURIComponent(target);
      }
      a.target = '_blank';
      a.rel = 'noopener noreferrer';
    });
  }

  function slug(text) {
    return text.trim().toLowerCase().replace(/[^\p{L}\p{N}\s_-]/gu, '').replace(/\s/g, '-');
  }

  /** Gives headings anchors, and scrolls inside the document instead of changing the page URL. */
  function linkHeadings(body) {
    var anchors = new Map();
    body.querySelectorAll('h1,h2,h3,h4,h5,h6').forEach(function(heading) {
      var base = slug(heading.textContent);
      var key = base;
      for (var n = 1; anchors.has(key); n++) key = base + '-' + n;
      anchors.set(key, heading);
    });
    body.addEventListener('click', function(event) {
      var link = event.target.closest('a[href^="#"]');
      if (!link) return;
      event.preventDefault();
      var name = link.getAttribute('href').slice(1);
      try { name = decodeURIComponent(name); } catch (e) { /* keep the raw name */ }
      var heading = anchors.get(name) || anchors.get(name.toLowerCase());
      if (heading) heading.scrollIntoView();
    });
  }

  // ── Mermaid ────────────────────────────────────────────────────────────────

  /** Replaces Mermaid code blocks by placeholders and returns them. */
  function extractDiagrams(fragment) {
    var diagrams = [];
    fragment.querySelectorAll('pre > code[class]').forEach(function(code) {
      // "mermaid", "Mermaid", "mermaid{theme=…}" and "{.mermaid}" are all in use.
      if (!/^language-\{?\.?mermaid(?![\w-])/i.test(code.className)) return;
      var holder = document.createElement('div');
      holder.className = 'md-diagram';
      code.parentNode.replaceWith(holder);
      diagrams.push({ holder: holder, source: code.textContent });
    });
    return diagrams;
  }

  function currentTheme() {
    return document.body.classList.contains('light') ? 'default' : 'dark';
  }

  function showDiagramError(diagram, error) {
    var notice = document.createElement('div');
    notice.className = 'md-notice';
    notice.textContent = '⚠ Mermaid diagram could not be rendered: ' + (error && error.message || error);
    var pre = document.createElement('pre');
    pre.textContent = diagram.source;
    diagram.holder.classList.add('md-diagram-error');
    diagram.holder.replaceChildren(notice, pre);
  }

  function renderDiagrams(view) {
    if (!view.diagrams.length) return Promise.resolve();
    var theme = currentTheme();
    view.theme = theme;
    function outdated() { return !view.root.isConnected || view.theme !== theme; }

    return loadScript(MERMAID).then(function() {
      // One at a time: a broken diagram must not affect the others.
      return view.diagrams.reduce(function(previous, diagram) {
        return previous.then(function() {
          if (outdated()) return;
          var id = 'md-diagram-' + (++diagramId);
          window.mermaid.initialize({ startOnLoad: false, securityLevel: 'strict',
                                      suppressErrorRendering: true, theme: theme });
          return window.mermaid.render(id, diagram.source).then(function(result) {
            if (outdated()) return;
            diagram.holder.classList.remove('md-diagram-error');
            diagram.holder.innerHTML = result.svg;
          }).catch(function(error) {
            if (!outdated()) showDiagramError(diagram, error);
          });
        });
      }, Promise.resolve());
    }).catch(function(error) {
      view.diagrams.forEach(function(diagram) { showDiagramError(diagram, error); });
    });
  }

  /** Drops views that were replaced, so that browsing many files does not keep them in memory. */
  function pruneViews() {
    activeViews = activeViews.filter(function(view) { return view.root.isConnected; });
  }

  // Diagram colors are baked into the SVG, so a theme switch needs a new rendering.
  new MutationObserver(function() {
    pruneViews();
    activeViews.forEach(function(view) {
      if (view.theme && view.theme !== currentTheme()) renderDiagrams(view);
    });
  }).observe(document.body, { attributes: true, attributeFilter: ['class'] });

  // ── Entry point ────────────────────────────────────────────────────────────

  /**
   * Renders Markdown into the container, replacing its content.
   *
   * @param options.path      server path of the document, used for relative links and images;
   *                          leave out where files next to the document must not be reachable
   * @param options.notice    optional message shown above the document
   * @param options.cancelled optional function; when it returns true the container is left alone
   * @returns a promise that is rejected when the renderer is unavailable, so that the caller can
   *          fall back to plain text
   */
  function render(container, text, options) {
    options = options || {};
    return Promise.all([loadScript(MARKED), loadScript(PURIFY)]).then(function() {
      if (options.cancelled && options.cancelled()) return;

      var parts = splitFrontMatter(text);
      var fragment = window.DOMPurify.sanitize(toHtml(parts.body), {
        USE_PROFILES: { html: true },
        FORBID_TAGS: ['style', 'form', 'button', 'select', 'textarea', 'dialog', 'map', 'area',
                      'picture', 'source', 'video', 'audio', 'track'],
        // No styles or names from the file: it must not be able to cover or imitate the page.
        FORBID_ATTR: ['style', 'id', 'name', 'srcset', 'background', 'popover'],
        RETURN_DOM_FRAGMENT: true
      });
      var diagrams = extractDiagrams(fragment);
      fragment.querySelectorAll('[class]').forEach(function(element) {
        if (!diagrams.some(function(d) { return d.holder === element; })) element.removeAttribute('class');
      });
      fragment.querySelectorAll('input:not([type="checkbox"])').forEach(function(input) { input.remove(); });
      rewriteReferences(fragment, options.path);

      var root = document.createElement('div');
      root.className = 'md-view';

      var toolbar = document.createElement('div');
      toolbar.className = 'md-toolbar';
      var toggle = document.createElement('button');
      toggle.type = 'button';
      toolbar.appendChild(toggle);
      root.appendChild(toolbar);

      if (options.notice) {
        var notice = document.createElement('div');
        notice.className = 'md-notice';
        notice.textContent = options.notice;
        root.appendChild(notice);
      }

      var body = document.createElement('div');
      body.className = 'md-body';
      if (parts.meta) {
        var meta = document.createElement('pre');
        meta.textContent = parts.meta;
        body.appendChild(meta);
      }
      body.appendChild(fragment);
      linkHeadings(body);
      root.appendChild(body);

      var source = document.createElement('pre');
      source.className = 'md-source';
      source.textContent = text;
      root.appendChild(source);

      function showSource(show) {
        body.style.display = show ? 'none' : '';
        source.style.display = show ? '' : 'none';
        toggle.textContent = show ? 'Show rendered' : 'Show source';
      }
      toggle.addEventListener('click', function() { showSource(source.style.display === 'none'); });
      showSource(false);

      container.replaceChildren(root);
      var view = { root: root, diagrams: diagrams, theme: null };
      pruneViews();
      activeViews.push(view);
      renderDiagrams(view);
    });
  }

  window.DocFinderMarkdown = { isMarkdown: isMarkdown, render: render };
})();
