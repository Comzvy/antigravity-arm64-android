/**
 * patches/catalogue/public-api.js - Public API for opening the Skills & Plugins Catalogue.
 */

window.__agCatalogue = {
  __installed: true,
  openModal: openCatalogueModal,
  closeModal: closeCatalogueModal,
  syncInstalled: syncCustomizationsStore,
  getSyncedState: buildSyncedCatalogueState,
  validateRepoUrl: validateCatalogueRepoUrl,
  PLUGINS: CATALOGUE_PLUGINS,
  SKILLS: CATALOGUE_SKILLS
};

window.__agOpenCatalogueModal = openCatalogueModal;
