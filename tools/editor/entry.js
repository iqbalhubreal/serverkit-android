// The code editor (CodeMirror 6), built into one offline file by tools/update_editor.sh.
import { EditorState } from '@codemirror/state';
import { EditorView, keymap, lineNumbers, highlightActiveLine, highlightActiveLineGutter, drawSelection } from '@codemirror/view';
import { history, historyKeymap, defaultKeymap, undo, redo, indentMore, indentWithTab,
  cursorCharLeft, cursorCharRight, cursorLineUp, cursorLineDown } from '@codemirror/commands';
import { indentOnInput, bracketMatching, indentUnit, getIndentUnit, syntaxHighlighting, foldGutter, foldKeymap } from '@codemirror/language';
import { closeBrackets, closeBracketsKeymap, autocompletion, completionKeymap } from '@codemirror/autocomplete';
import { search, searchKeymap, openSearchPanel, closeSearchPanel, searchPanelOpen, highlightSelectionMatches } from '@codemirror/search';
import { classHighlighter } from '@lezer/highlight';
import { javascript } from '@codemirror/lang-javascript';
import { html } from '@codemirror/lang-html';
import { css } from '@codemirror/lang-css';
import { python } from '@codemirror/lang-python';
import { json } from '@codemirror/lang-json';
import { markdown } from '@codemirror/lang-markdown';

function language(path) {
  const ext = (path.split('.').pop() || '').toLowerCase();
  if (['js', 'mjs', 'cjs', 'jsx'].includes(ext)) return javascript({ jsx: true });
  if (ext === 'ts' || ext === 'tsx') return javascript({ typescript: true, jsx: ext === 'tsx' });
  if (ext === 'html' || ext === 'htm' || ext === 'svg' || ext === 'xml') return html();
  if (ext === 'css') return css();
  if (ext === 'py') return python();
  if (['json', 'map', 'webmanifest', 'gltf'].includes(ext)) return json();
  if (ext === 'md') return markdown();
  return [];
}

// Colours come from app.css, so light and dark mode follow the rest of the app.
const theme = EditorView.theme({
  '&': { height: '100%', backgroundColor: 'var(--panel)', color: 'var(--ink)', fontSize: '13px' },
  '&.cm-focused': { outline: 'none' },
  '.cm-scroller': { fontFamily: 'ui-monospace, Menlo, Consolas, monospace', lineHeight: '1.55' },
  '.cm-content': { caretColor: 'var(--accent)' },
  '.cm-cursor': { borderLeft: '2px solid var(--accent)' },
  '.cm-gutters': { backgroundColor: 'var(--bg)', color: 'var(--muted)', border: 'none' },
  '.cm-activeLine': { backgroundColor: 'rgba(127,127,127,.10)' },
  '.cm-activeLineGutter': { backgroundColor: 'var(--soft)', color: 'var(--ink)' },
  '&.cm-focused > .cm-scroller > .cm-selectionLayer .cm-selectionBackground, .cm-selectionBackground':
    { backgroundColor: 'rgba(45,170,160,.28)' },
  '.cm-selectionMatch': { backgroundColor: 'rgba(251,191,36,.22)' },
  '.cm-searchMatch': { backgroundColor: 'rgba(251,191,36,.40)' },
  '.cm-searchMatch-selected': { backgroundColor: 'rgba(249,115,22,.60)' },
  '&.cm-focused .cm-matchingBracket, .cm-matchingBracket': { backgroundColor: 'rgba(45,170,160,.35)' },
  '.cm-tooltip': { backgroundColor: 'var(--panel)', color: 'var(--ink)', border: '1px solid var(--line)' },
  '.cm-panels': { backgroundColor: 'var(--bg)', color: 'var(--ink)' },
  '.cm-panels-top': { borderBottom: '1px solid var(--line)' },
  // Two rows (find, replace): the keyboard leaves little room for anything taller.
  '.cm-panel.cm-search': { padding: '4px 30px 6px 6px', fontSize: '14px' },
  '.cm-panel.cm-search input.cm-textfield': { fontSize: '16px', padding: '5px 8px', margin: '2px 4px 2px 0', width: '42%',
    backgroundColor: 'var(--panel)', color: 'var(--ink)', border: '1px solid var(--line)', borderRadius: '8px' },
  '.cm-panel.cm-search .cm-button': { fontSize: '13px', padding: '6px 8px', margin: '2px 4px 2px 0', backgroundImage: 'none',
    backgroundColor: 'var(--panel)', color: 'var(--ink)', border: '1px solid var(--line)', borderRadius: '8px' },
  '.cm-panel.cm-search [name=select], .cm-panel.cm-search label': { display: 'none' },
  '.cm-panel.cm-search [name=close]': { fontSize: '24px', top: '6px', right: '8px', color: 'var(--ink)' },
  '.tok-keyword': { color: 'var(--syn-keyword)' },
  '.tok-string, .tok-string2': { color: 'var(--syn-string)' },
  '.tok-comment': { color: 'var(--muted)', fontStyle: 'italic' },
  '.tok-number, .tok-atom, .tok-bool, .tok-literal': { color: 'var(--syn-number)' },
  '.tok-typeName, .tok-className, .tok-namespace': { color: 'var(--syn-type)' },
  '.tok-propertyName': { color: 'var(--syn-property)' },
  '.tok-definition, .tok-macroName, .tok-labelName': { color: 'var(--syn-name)' },
  '.tok-operator, .tok-punctuation, .tok-meta': { color: 'var(--muted)' },
  '.tok-heading': { color: 'var(--syn-keyword)', fontWeight: '700' },
  '.tok-link, .tok-url': { color: 'var(--syn-name)', textDecoration: 'underline' },
  '.tok-emphasis': { fontStyle: 'italic' },
  '.tok-strong': { fontWeight: '700' },
});

const COMMANDS = {
  undo, redo, left: cursorCharLeft, right: cursorCharRight, up: cursorLineUp, down: cursorLineDown,
  // With text selected, Tab indents those lines; otherwise it adds spaces up to the next stop.
  tab: (view) => {
    const { state } = view, at = state.selection.main;
    if (!at.empty) return indentMore(view);
    const unit = getIndentUnit(state), column = at.head - state.doc.lineAt(at.head).from;
    view.dispatch(state.replaceSelection(' '.repeat(unit - column % unit)), { scrollIntoView: true, userEvent: 'input' });
    return true;
  },
  search: (view) => searchPanelOpen(view.state) ? closeSearchPanel(view) : openSearchPanel(view),
};

function create(parent, options) {
  const text = options.text;
  const view = new EditorView({
    parent,
    state: EditorState.create({
      doc: text,
      extensions: [
        // The app's security policy only allows style sheets that carry this mark.
        EditorView.cspNonce.of('serverkit'),
        /\r\n/.test(text) ? EditorState.lineSeparator.of('\r\n') : [],       // keep Windows line endings
        lineNumbers(), foldGutter(), highlightActiveLineGutter(), highlightActiveLine(), drawSelection(),
        history(), indentOnInput(), bracketMatching(), closeBrackets(), autocompletion(),
        highlightSelectionMatches(), search({ top: true }), syntaxHighlighting(classHighlighter),
        indentUnit.of(/\.py$/i.test(options.path) ? '    ' : '  '),
        language(options.path),
        keymap.of([...closeBracketsKeymap, ...defaultKeymap, ...searchKeymap, ...historyKeymap,
          ...foldKeymap, ...completionKeymap, indentWithTab]),
        EditorView.lineWrapping,
        EditorView.contentAttributes.of({ 'aria-label': options.path, spellcheck: 'false',
          autocapitalize: 'off', autocorrect: 'off', autocomplete: 'off' }),
        theme,
        EditorView.updateListener.of((u) => { if (u.docChanged) options.onChange(); }),
      ],
    }),
  });
  const original = view.state.doc;
  return {
    getText: () => view.state.sliceDoc(),
    changed: () => !view.state.doc.eq(original),
    run: (name) => { COMMANDS[name](view); },
    insert: (s) => view.dispatch(view.state.replaceSelection(s), { scrollIntoView: true, userEvent: 'input.type' }),
    destroy: () => view.destroy(),
  };
}

window.CodeEditor = { create };
