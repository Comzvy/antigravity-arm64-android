/**
 * patches/remote_desktop/public-api.js - Public API for Remote Desktop QR scanner.
 */

window.__agRemoteDesktop = {
  openModal: function () { openRemoteModal(false); },
  openScanner: function () { openRemoteModal(true); },
  closeModal: closeRemoteModal
};
