/**
 * patches/app_updates/public-api.js - Register native push handler
 * `window.__onAgAppUpdateState`, install injector, and expose `window.__agAppUpdates`.
 */
'use strict';

if (typeof window !== 'undefined' && !window.__AG_APP_UPDATES_INSTALLED__) {
  window.__AG_APP_UPDATES_INSTALLED__ = true;
  window.__onAgAppUpdateState = function (st) {
    applyLiveUpdateState(st, { allowAutoPopup: true });
  };
  installAppUpdatesInjector();
  window.__agAppUpdates = {
    installed: true,
    repoUrl: APP_UPDATES_REPO_URL,
    releasesUrl: APP_UPDATES_RELEASES_URL,
    isAndroidNativeUpdaterAvailable: isAndroidNativeUpdaterAvailable,
    getState: function () {
      return getEffectiveUpdateState();
    },
    checkUpdates: function (force) {
      return invokeUpdateAction('check', force !== false);
    },
    downloadUpdate: function () {
      return invokeUpdateAction('download');
    },
    cancelDownload: function () {
      return invokeUpdateAction('cancel');
    },
    installUpdate: function () {
      return invokeUpdateAction('install');
    },
    openModal: function (stateOverride) {
      return openAppUpdateModal(stateOverride);
    },
    closeModal: function () {
      closeAppUpdateModal();
    },
    renderMarkdownNotes: renderUpdateMarkdownNotes,
    refreshCard: refreshAppUpdatesCard
  };
}
