/**
 * patches/terminal_mobile/copy.js - Clean terminal buffer text extraction
 * (joining soft-wrapped rows), smart quick-copy chip detection (device codes,
 * URLs), and a native selectable text bottom sheet for effortless mobile copying.
 */

var activeCopyModal = null;

/**
 * Extracts clean plain text from an xterm.js terminal buffer, properly joining
 * soft-wrapped lines (line.isWrapped) so URLs and codes are never split across newlines.
 */
function extractBufferText(term, opts) {
  var o = opts || {};
  if (!term || !term.buffer || !term.buffer.active) return '';
  var buf = term.buffer.active;
  var totalLines = typeof buf.length === 'number' ? buf.length : 0;
  if (totalLines <= 0) return '';

  var start = 0;
  var end = totalLines;
  if (o.visibleOnly) {
    var vp = typeof buf.viewportY === 'number' ? buf.viewportY : 0;
    var rows = typeof term.rows === 'number' && term.rows > 0 ? term.rows : 24;
    start = Math.max(0, vp);
    end = Math.min(totalLines, start + rows);
  } else if (typeof o.maxLines === 'number' && o.maxLines > 0 && totalLines > o.maxLines) {
    start = totalLines - o.maxLines;
  }

  var logicalLines = [];
  for (var i = start; i < end; i++) {
    var line = typeof buf.getLine === 'function' ? buf.getLine(i) : null;
    if (!line || typeof line.translateToString !== 'function') continue;
    var nextLine = (i + 1 < end && typeof buf.getLine === 'function') ? buf.getLine(i + 1) : null;
    var nextWrapped = Boolean(nextLine && nextLine.isWrapped);
    // Keep trailing spaces on wrapped segments (when next row continues this line), trim on logical ends.
    var chunk = line.translateToString(!nextWrapped);
    if (line.isWrapped && logicalLines.length > 0) {
      logicalLines[logicalLines.length - 1] += chunk;
    } else {
      logicalLines.push(chunk);
    }
  }

  while (logicalLines.length > 0 && logicalLines[logicalLines.length - 1].trim() === '') {
    logicalLines.pop();
  }
  while (logicalLines.length > 0 && logicalLines[0].trim() === '') {
    logicalLines.shift();
  }
  return logicalLines.join('\n');
}

/**
 * Detects high-value copyable tokens from recent terminal output (e.g. GitHub/OAuth
 * one-time device codes like 3E78-1CD1 and HTTP/HTTPS URLs) for one-tap copying.
 */
function extractQuickChips(text) {
  var str = typeof text === 'string' ? text : '';
  if (!str) return [];
  var found = [];
  var seen = Object.create(null);

  function addChip(kind, value, label) {
    var v = String(value || '').trim();
    if (!v || seen[v]) return;
    seen[v] = true;
    found.push({ kind: kind, value: v, label: label || v });
  }

  // Explicit device/verification code context (e.g. "one-time code: 3E78-1CD1" or "code: WDJB-MJHT")
  var ctxCodeRe = /(?:one-time\s+code|device\s+code|user\s+code|code)\s*[:=]\s*([A-Z0-9]{3,6}-[A-Z0-9]{3,6})/gi;
  var codeMatches = [];
  var m;
  while ((m = ctxCodeRe.exec(str)) !== null) {
    codeMatches.push(m[1].toUpperCase());
  }
  // Standalone 4-4 alphanumeric codes containing at least one digit (e.g. 3E78-1CD1)
  var codeRe = /\b([A-Z0-9]{4}-[A-Z0-9]{4})\b/g;
  while ((m = codeRe.exec(str)) !== null) {
    if (/[0-9]/.test(m[1])) {
      codeMatches.push(m[1]);
    }
  }
  for (var c = codeMatches.length - 1; c >= 0 && found.length < 3; c--) {
    addChip('code', codeMatches[c], 'Code: ' + codeMatches[c]);
  }

  // HTTP(S) URLs
  var urlRe = /https?:\/\/[^\s"'<>)\]]+/g;
  var urlMatches = [];
  while ((m = urlRe.exec(str)) !== null) {
    var cleaned = m[0].replace(/[.,;:!?]+$/, '');
    if (cleaned.length > 8) urlMatches.push(cleaned);
  }
  for (var u = urlMatches.length - 1; u >= 0 && found.length < 5; u--) {
    var shortUrl = urlMatches[u].replace(/^https?:\/\//, '');
    if (shortUrl.length > 28) shortUrl = shortUrl.slice(0, 26) + '\u2026';
    addChip('url', urlMatches[u], shortUrl);
  }

  return found;
}

function getSelectedTextInside(el) {
  try {
    if (!window.getSelection) return '';
    var sel = window.getSelection();
    if (!sel || sel.isCollapsed || sel.rangeCount === 0) return '';
    var text = sel.toString();
    if (!text) return '';
    if (el) {
      var anchor = sel.anchorNode;
      var focus = sel.focusNode;
      if ((anchor && !el.contains(anchor)) && (focus && !el.contains(focus))) {
        return '';
      }
    }
    return text;
  } catch (_) {
    return '';
  }
}

function closeSelectCopyModal() {
  if (!activeCopyModal) return false;
  var modal = activeCopyModal;
  activeCopyModal = null;
  try {
    if (modal.swipe && typeof modal.swipe.destroy === 'function') {
      modal.swipe.destroy();
    }
  } catch (_) {}
  try {
    if (modal.backdrop && modal.backdrop.parentNode) {
      modal.backdrop.parentNode.removeChild(modal.backdrop);
    }
  } catch (_) {}
  try {
    if (modal.term && typeof modal.term.focus === 'function') {
      modal.term.focus();
    }
  } catch (_) {}
  return true;
}

function openSelectCopyModal(term) {
  if (!document || !document.body) return false;
  var targetTerm = term || (typeof getActiveTerminal === 'function' ? getActiveTerminal() : null);
  if (!targetTerm) return false;

  ensureTerminalMobileStyles();
  closeSelectCopyModal();

  var fullText = extractBufferText(targetTerm, { maxLines: 600 });
  var visibleText = extractBufferText(targetTerm, { visibleOnly: true });
  var displayText = fullText || visibleText || '(Terminal output is empty)';
  var chips = extractQuickChips(visibleText || fullText);

  var backdrop = document.createElement('div');
  backdrop.className = 'agy-term-copy-backdrop';
  backdrop.setAttribute('data-testid', 'terminal-select-copy-backdrop');

  var sheet = document.createElement('div');
  sheet.className = 'agy-term-copy-sheet';
  sheet.setAttribute('role', 'dialog');
  sheet.setAttribute('aria-modal', 'true');
  sheet.setAttribute('aria-label', 'Select and Copy Terminal Output');
  sheet.setAttribute('data-testid', 'terminal-select-copy-sheet');

  var handle = document.createElement('div');
  handle.className = 'agy-sheet-handle';
  var handlePill = document.createElement('div');
  handlePill.className = 'agy-sheet-handle-pill';
  handle.appendChild(handlePill);
  sheet.appendChild(handle);

  var header = document.createElement('div');
  header.className = 'agy-term-copy-header';
  var titleWrap = document.createElement('div');
  var title = document.createElement('div');
  title.className = 'agy-term-copy-title';
  title.textContent = 'Select & Copy Terminal Text';
  var sub = document.createElement('div');
  sub.className = 'agy-term-copy-sub';
  sub.textContent = 'Long-press any text below to select, or tap a quick action';
  titleWrap.appendChild(title);
  titleWrap.appendChild(sub);

  var closeBtn = document.createElement('button');
  closeBtn.type = 'button';
  closeBtn.className = 'agy-term-copy-btn';
  closeBtn.textContent = 'Done';
  closeBtn.setAttribute('data-testid', 'terminal-select-copy-close');
  closeBtn.addEventListener('click', function () {
    closeSelectCopyModal();
  });

  header.appendChild(titleWrap);
  header.appendChild(closeBtn);
  sheet.appendChild(header);

  if (chips.length > 0) {
    var chipsBar = document.createElement('div');
    chipsBar.className = 'agy-term-copy-chips';
    chipsBar.setAttribute('data-testid', 'terminal-quick-copy-chips');
    function appendChipButton(chip) {
      var btn = document.createElement('button');
      btn.type = 'button';
      btn.className = 'agy-term-copy-chip';
      btn.textContent = chip.label;
      btn.title = 'Tap to copy: ' + chip.value;
      btn.addEventListener('click', function () {
        copyText(chip.value, { message: 'Copied: ' + chip.value });
      });
      chipsBar.appendChild(btn);
    }
    for (var i = 0; i < chips.length; i++) {
      appendChipButton(chips[i]);
    }
    sheet.appendChild(chipsBar);
  }

  var textWrap = document.createElement('div');
  textWrap.className = 'agy-term-copy-text-wrap';
  textWrap.setAttribute('data-agy-no-swipe-dismiss', '1');
  var pre = document.createElement('pre');
  pre.className = 'agy-term-copy-pre';
  pre.setAttribute('data-testid', 'terminal-select-copy-text');
  pre.setAttribute('data-agy-no-swipe-dismiss', '1');
  pre.textContent = displayText;
  textWrap.appendChild(pre);
  sheet.appendChild(textWrap);

  var footer = document.createElement('div');
  footer.className = 'agy-term-copy-footer';
  var leftBtns = document.createElement('div');
  leftBtns.className = 'agy-term-copy-btn-row';

  var copySelBtn = document.createElement('button');
  copySelBtn.type = 'button';
  copySelBtn.className = 'agy-term-copy-btn primary';
  copySelBtn.textContent = 'Copy Selection';
  copySelBtn.setAttribute('data-testid', 'terminal-copy-selection-btn');
  copySelBtn.addEventListener('click', function () {
    var sel = getSelectedTextInside(pre);
    if (sel) {
      copyText(sel, { message: 'Copied selection' });
      closeSelectCopyModal();
    } else if (visibleText) {
      copyText(visibleText, { message: 'Copied visible output' });
      closeSelectCopyModal();
    } else {
      showTermToast('Select text first or tap Copy All');
    }
  });

  var copyVisBtn = document.createElement('button');
  copyVisBtn.type = 'button';
  copyVisBtn.className = 'agy-term-copy-btn';
  copyVisBtn.textContent = 'Copy Visible';
  copyVisBtn.setAttribute('data-testid', 'terminal-copy-visible-btn');
  copyVisBtn.addEventListener('click', function () {
    if (!visibleText) {
      showTermToast('Nothing to copy');
      return;
    }
    copyText(visibleText, { message: 'Copied visible screen' });
    closeSelectCopyModal();
  });

  var copyAllBtn = document.createElement('button');
  copyAllBtn.type = 'button';
  copyAllBtn.className = 'agy-term-copy-btn';
  copyAllBtn.textContent = 'Copy All';
  copyAllBtn.setAttribute('data-testid', 'terminal-copy-all-btn');
  copyAllBtn.addEventListener('click', function () {
    if (!fullText && !visibleText) {
      showTermToast('Nothing to copy');
      return;
    }
    copyText(fullText || visibleText, { message: 'Copied terminal history' });
    closeSelectCopyModal();
  });

  leftBtns.appendChild(copySelBtn);
  leftBtns.appendChild(copyVisBtn);
  leftBtns.appendChild(copyAllBtn);
  footer.appendChild(leftBtns);
  sheet.appendChild(footer);

  backdrop.appendChild(sheet);
  backdrop.addEventListener('click', function (ev) {
    if (ev.target === backdrop) {
      closeSelectCopyModal();
    }
  });

  document.body.appendChild(backdrop);

  // Scroll to bottom so the latest output (codes, prompts, errors) is immediately visible.
  try {
    textWrap.scrollTop = textWrap.scrollHeight;
  } catch (_) {}

  var swipe = null;
  try {
    if (typeof window.__agAttachSwipeDismiss === 'function') {
      swipe = window.__agAttachSwipeDismiss(backdrop, sheet, function () {
        closeSelectCopyModal();
      }, {
        handleEl: handle,
        headerEl: header,
        scrollEl: textWrap
      });
    }
  } catch (_) {}

  activeCopyModal = {
    backdrop: backdrop,
    sheet: sheet,
    pre: pre,
    term: targetTerm,
    swipe: swipe
  };
  return true;
}

function copySelectionOrVisible(term) {
  var targetTerm = term || (typeof getActiveTerminal === 'function' ? getActiveTerminal() : null);
  if (!targetTerm) return Promise.resolve(false);

  var selected = '';
  try {
    if (typeof targetTerm.hasSelection === 'function' && targetTerm.hasSelection() && typeof targetTerm.getSelection === 'function') {
      selected = targetTerm.getSelection() || '';
    }
  } catch (_) {}

  if (selected) {
    try {
      if (typeof targetTerm.clearSelection === 'function') targetTerm.clearSelection();
    } catch (_) {}
    return copyText(selected, { message: 'Copied selection' });
  }

  var visible = extractBufferText(targetTerm, { visibleOnly: true });
  if (!visible) {
    showTermToast('Terminal is empty');
    return Promise.resolve(false);
  }
  return copyText(visible, { message: 'Copied visible output' });
}
