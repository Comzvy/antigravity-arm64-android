/**
 * patches/plugin_layout/public-api.js - Install and expose Plugin &
 * Customizations responsive layout fixes.
 */
var global = window;

if (global.__AG_PLUGIN_LAYOUT__) return;
global.__AG_PLUGIN_LAYOUT__ = true;

var doc = global.document;
if (doc) {
  try {
    installPluginLayoutStyles(doc);
  } catch (_) {}
}

global.__agPluginLayout = {
  installed: true,
  styleId: PLUGIN_LAYOUT_STYLE_ID,
  getStylesCss: getPluginLayoutCss,
  install: installPluginLayoutStyles
};
