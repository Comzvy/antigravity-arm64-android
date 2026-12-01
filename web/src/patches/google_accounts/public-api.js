/**
 * patches/google_accounts/public-api.js - Public window.__agGoogleAccounts facade.
 */
window.__agGoogleAccounts = {
  __installed: true,
  openModal: openGoogleAccountsModal,
  closeModal: closeGoogleAccountsModal,
  refresh: refreshGoogleAccountsUi,
  refreshLiveQuota: refreshLiveQuota,
  onUserStatus: onUserStatus,
  onQuotaSummary: onQuotaSummary,
  onTaskQuotaError: onTaskQuotaError,
  onStepQuotaError: onStepQuotaError,
  onModelQuotaBlocked: onModelQuotaBlocked
};
