// Copying addresses: a click on an element with `data-copy` (a device's MAC
// or IP, web/pages/) puts that value on the clipboard and says so in a toast.
// A click that ends a text selection selects, and copies nothing.
//
// The page is usually served over plain http on the LAN, where the async
// Clipboard API does not exist: there it falls back to execCommand('copy')
// on a hidden textarea.
//
// The listener is on the document, so values in a view patched by navigation
// (navigate.js) need nothing re-installed.

const TOAST_MS = 1500;
let toast = null, toastTimer = 0;

function legacyCopy(text) {
  const area = document.createElement('textarea');
  area.className = 'copy-buffer';
  area.value = text;
  area.setAttribute('readonly', '');
  document.body.append(area);
  area.select();
  try { return document.execCommand('copy'); } catch { return false; } finally { area.remove(); }
}

async function copy(text) {
  if (window.isSecureContext && navigator.clipboard) {
    try { await navigator.clipboard.writeText(text); return true; } catch { /* fall through */ }
  }
  return legacyCopy(text);
}

function say(message) {
  if (!toast) {
    toast = document.createElement('p');
    toast.className = 'copy-toast';
    toast.setAttribute('role', 'status');
    document.body.append(toast);
  }
  toast.textContent = message;
  toast.classList.add('shown');
  clearTimeout(toastTimer);
  toastTimer = setTimeout(() => toast.classList.remove('shown'), TOAST_MS);
}

async function onClick(e) {
  const target = e.target instanceof Element ? e.target.closest('[data-copy]') : null;
  if (!target || !target.dataset.copy) return;
  const selection = window.getSelection();
  if (selection && !selection.isCollapsed && target.contains(selection.anchorNode)) return;
  const value = target.dataset.copy;
  say((await copy(value)) ? `Copied ${value}` : `Could not copy ${value}`);
}

export function install() {
  document.addEventListener('click', onClick);
}
