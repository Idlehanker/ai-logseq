# Desktop code blocks render blank

## Symptom

In the packaged desktop app, a block containing a fenced code block
(` ```bash … ``` `) renders the language label ("bash") and the Copy button but
the code area itself is empty. The blank area has a plausible height, so the
block layout looks intact.

## Root cause

Two independent faults, both in the packaged desktop app only.

### 1. `lsp://` resolved `/static/…` to a path that does not exist

`shadow-cljs.edn` for the `:app` build sets:

```clojure
:output-dir "./static/js"
:asset-path "/static/js"
```

The `:code-editor` module therefore requests
`lsp://logseq.com/static/js/code-editor.js`. The `lsp://` handler in
`src/electron/electron/core.cljs` resolved every non-plugin URL as
`(__dirname pathname)`, i.e. `resources/app.asar/static/js/code-editor.js`.

Packaging flattens `static/` into the app root, so the file actually lives at
`resources/app.asar/js/code-editor.js`. The request failed with
`net::ERR_FILE_NOT_FOUND`, `lazy_editor/load-code-editor!` rejected,
`loaded?` stayed `false`, and `editor-aux` kept rendering only the placeholder
`div` sized by `editor-placeholder-height` — the blank area.

### 2. `code-editor.js` did not match `main.js`

After fixing the path, the module loaded but threw
`TypeError: $APP.Rc is not a function` at `code-editor.js:1499`.

`main.js` and `code-editor.js` are two separately packaged bundles that share
module symbols. They must come from the same build. Any manual redeploy that
replaces one without the other produces a symbol-table mismatch.

## Fix

`src/electron/electron/core.cljs`, `lsp://` protocol handler `:else` branch:
strip a leading `/static` before joining with `__dirname`, so `/static/x`
resolves to the flattened `/x`.

When redeploying bundles into `app.asar`, always copy **both** `js/main.js` and
`js/code-editor.js` from the same build output.

## Verification

1. Console before fix: `GET lsp://logseq.com/static/js/code-editor.js
   net::ERR_FILE_NOT_FOUND`.
2. Console after path fix: file loads, but
   `TypeError: $APP.Rc is not a function` at `code-editor.js:1499`.
3. After deploying a matching `code-editor.js`, fenced code blocks render their
   content in the desktop app.

The size check used while verifying: `js/main.js` asar == source and
`js/code-editor.js` asar == source.

## Notes

Both faults exist in the shipped 2.0.2 package as well; this is not specific to
a locally built asar. `asar` contains `/js/code-editor.js` and no `/static`
directory in the upstream build too, so the `asset-path` mismatch affects every
desktop install.
