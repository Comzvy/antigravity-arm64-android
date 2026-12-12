package com.agy.ui.webview;

import android.content.Context;
import android.graphics.Rect;
import android.view.ActionMode;
import android.view.Menu;
import android.view.MenuItem;
import android.view.View;
import android.webkit.WebView;

import com.agy.bridge.AndroidBridge;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.List;

/**
 * Pure-JVM unit tests for {@link AgyWebView} and {@link TerminalActionMode}:
 * verifies zero impact outside terminal context, native Paste ordering right
 * after Copy, duplicate Paste suppression (including localized/Chromium IDs),
 * dynamic onPrepareActionMode sync across menu.clear(), click dispatch, and
 * non-toast clipboard MIME checks.
 */
public final class TerminalActionModeTest {

    private static int passed = 0;

    private static void assertTrue(String label, boolean cond) {
        if (!cond) {
            throw new AssertionError(label + ": expected true");
        }
        passed++;
    }

    private static void assertFalse(String label, boolean cond) {
        if (cond) {
            throw new AssertionError(label + ": expected false");
        }
        passed++;
    }

    private static void assertEq(String label, Object expected, Object actual) {
        if (expected == null ? actual != null : !expected.equals(actual)) {
            throw new AssertionError(label + ": expected <" + expected + "> but got <" + actual + ">");
        }
        passed++;
    }

    private static final class FakeMenuItemData {
        final int groupId;
        final int itemId;
        final int order;
        CharSequence title;
        boolean visible = true;
        int showAsAction = 0;
        final MenuItem proxy;

        FakeMenuItemData(int groupId, int itemId, int order, CharSequence title) {
            this.groupId = groupId;
            this.itemId = itemId;
            this.order = order;
            this.title = title;
            this.proxy = (MenuItem) Proxy.newProxyInstance(
                    MenuItem.class.getClassLoader(),
                    new Class<?>[]{MenuItem.class},
                    new InvocationHandler() {
                        @Override
                        public Object invoke(Object proxyObj, Method method, Object[] args) {
                            String name = method.getName();
                            if ("getItemId".equals(name)) {
                                return FakeMenuItemData.this.itemId;
                            }
                            if ("getGroupId".equals(name)) {
                                return FakeMenuItemData.this.groupId;
                            }
                            if ("getOrder".equals(name)) {
                                return FakeMenuItemData.this.order;
                            }
                            if ("getTitle".equals(name)) {
                                return FakeMenuItemData.this.title;
                            }
                            if ("isVisible".equals(name)) {
                                return FakeMenuItemData.this.visible;
                            }
                            if ("setVisible".equals(name) && args != null && args.length == 1) {
                                FakeMenuItemData.this.visible = Boolean.TRUE.equals(args[0]);
                                return proxyObj;
                            }
                            if ("setShowAsAction".equals(name) && args != null && args.length == 1) {
                                FakeMenuItemData.this.showAsAction = ((Integer) args[0]).intValue();
                                return null;
                            }
                            if ("setShowAsActionFlags".equals(name) && args != null && args.length == 1) {
                                FakeMenuItemData.this.showAsAction = ((Integer) args[0]).intValue();
                                return proxyObj;
                            }
                            if ("equals".equals(name) && args != null && args.length == 1) {
                                return Boolean.valueOf(proxyObj == args[0]);
                            }
                            if ("hashCode".equals(name)) {
                                return Integer.valueOf(System.identityHashCode(proxyObj));
                            }
                            return defaultReturn(method.getReturnType(), proxyObj);
                        }
                    });
        }
    }

    private static final class FakeMenu {
        final List<FakeMenuItemData> items = new ArrayList<FakeMenuItemData>();
        final Menu proxy;

        FakeMenu() {
            this.proxy = (Menu) Proxy.newProxyInstance(
                    Menu.class.getClassLoader(),
                    new Class<?>[]{Menu.class},
                    new InvocationHandler() {
                        @Override
                        public Object invoke(Object proxyObj, Method method, Object[] args) {
                            String name = method.getName();
                            if ("size".equals(name)) {
                                return items.size();
                            }
                            if ("getItem".equals(name) && args != null && args.length == 1) {
                                return items.get(((Integer) args[0]).intValue()).proxy;
                            }
                            if ("findItem".equals(name) && args != null && args.length == 1) {
                                int id = ((Integer) args[0]).intValue();
                                for (FakeMenuItemData entry : items) {
                                    if (entry.itemId == id) {
                                        return entry.proxy;
                                    }
                                }
                                return null;
                            }
                            if ("add".equals(name) && args != null && args.length == 4
                                    && args[3] instanceof CharSequence) {
                                int groupId = ((Integer) args[0]).intValue();
                                int itemId = ((Integer) args[1]).intValue();
                                int order = ((Integer) args[2]).intValue();
                                CharSequence title = (CharSequence) args[3];
                                return addOrdered(groupId, itemId, order, title).proxy;
                            }
                            if ("removeItem".equals(name) && args != null && args.length == 1) {
                                int id = ((Integer) args[0]).intValue();
                                for (int i = 0; i < items.size(); i++) {
                                    if (items.get(i).itemId == id) {
                                        items.remove(i);
                                        break;
                                    }
                                }
                                return null;
                            }
                            if ("clear".equals(name)) {
                                items.clear();
                                return null;
                            }
                            if ("equals".equals(name) && args != null && args.length == 1) {
                                return Boolean.valueOf(proxyObj == args[0]);
                            }
                            if ("hashCode".equals(name)) {
                                return Integer.valueOf(System.identityHashCode(proxyObj));
                            }
                            return defaultReturn(method.getReturnType(), proxyObj);
                        }
                    });
        }

        FakeMenuItemData addOrdered(int groupId, int itemId, int order, CharSequence title) {
            FakeMenuItemData entry = new FakeMenuItemData(groupId, itemId, order, title);
            int insertAt = items.size();
            for (int i = 0; i < items.size(); i++) {
                if (items.get(i).order > order) {
                    insertAt = i;
                    break;
                }
            }
            items.add(insertAt, entry);
            return entry;
        }
    }

    private static Object defaultReturn(Class<?> type, Object self) {
        if (type == void.class) {
            return null;
        }
        if (type == boolean.class) {
            return Boolean.FALSE;
        }
        if (type == int.class) {
            return Integer.valueOf(0);
        }
        if (type == char.class) {
            return Character.valueOf('\0');
        }
        if (type.isInstance(self)) {
            return self;
        }
        return null;
    }

    private static void testAgyWebViewContract() throws Exception {
        assertTrue("AgyWebView extends WebView", WebView.class.isAssignableFrom(AgyWebView.class));
        Constructor<AgyWebView> ctor = AgyWebView.class.getConstructor(Context.class, AndroidBridge.class);
        assertTrue("AgyWebView(Context, AndroidBridge) exists", ctor != null);
        Method m1 = AgyWebView.class.getDeclaredMethod("startActionMode", ActionMode.Callback.class);
        assertEq("startActionMode(Callback) returns ActionMode", ActionMode.class, m1.getReturnType());
        Method m2 = AgyWebView.class.getDeclaredMethod("startActionMode", ActionMode.Callback.class, int.class);
        assertEq("startActionMode(Callback, int) returns ActionMode", ActionMode.class, m2.getReturnType());
        assertTrue("PASTE_JS targets __agTerminalMobile.pasteFromClipboard",
                TerminalActionMode.PASTE_JS.contains("window.__agTerminalMobile.pasteFromClipboard"));
    }

    private static void testConversationUntouchedWhenInactive() {
        final ActionMode.Callback raw = new ActionMode.Callback() {
            @Override
            public boolean onCreateActionMode(ActionMode mode, Menu menu) {
                return true;
            }

            @Override
            public boolean onPrepareActionMode(ActionMode mode, Menu menu) {
                return false;
            }

            @Override
            public boolean onActionItemClicked(ActionMode mode, MenuItem item) {
                return false;
            }

            @Override
            public void onDestroyActionMode(ActionMode mode) {
            }
        };

        // Null bridge leaves callback completely untouched
        assertTrue("wrapCallback with null bridge returns original callback",
                TerminalActionMode.wrapCallback(null, null, null, raw) == raw);

        // Inactive terminal context leaves Conversation callback completely untouched
        TerminalActionMode.StateProvider inactiveState = new TerminalActionMode.StateProvider() {
            @Override
            public boolean isTerminalContextActive() {
                return false;
            }

            @Override
            public boolean hasClipboardText() {
                return true;
            }
        };
        assertTrue("wrapPlainCallback returns original callback outside terminal",
                TerminalActionMode.wrapPlainCallback(raw, inactiveState, null, "Paste", "Copy") == raw);

        // Double-wrap guard returns already-wrapped callback unchanged
        TerminalActionMode.StateProvider activeState = new TerminalActionMode.StateProvider() {
            @Override
            public boolean isTerminalContextActive() {
                return true;
            }

            @Override
            public boolean hasClipboardText() {
                return true;
            }
        };
        ActionMode.Callback wrapped =
                TerminalActionMode.wrapPlainCallback(raw, activeState, null, "Paste", "Copy");
        assertTrue("active terminal wraps callback", wrapped != raw);
        assertTrue("wrapping already-wrapped callback is idempotent",
                TerminalActionMode.wrapPlainCallback(wrapped, activeState, null, "Paste", "Copy") == wrapped);
    }

    private static void testSyncPasteOrderingAndDeduplication() {
        // 1. Chromium-style private IDs with localized Indonesian labels ("Salin" / "Tempel")
        FakeMenu menu = new FakeMenu();
        menu.addOrdered(100, 0x7f0b0001, 2, "Salin");
        menu.addOrdered(100, 0x7f0b0002, 5, "Bagikan");
        menu.addOrdered(100, 0x7f0b0003, 6, "Pilih semua");

        boolean changed = TerminalActionMode.syncPasteMenuItem(
                menu.proxy, true, true, "Tempel", "Salin");
        assertTrue("syncPasteMenuItem adds localized Tempel", changed);
        assertEq("menu has 4 items", Integer.valueOf(4), Integer.valueOf(menu.items.size()));
        assertEq("item[0] is Salin", "Salin", menu.items.get(0).title);
        assertEq("item[1] is Tempel right after Salin", "Tempel", menu.items.get(1).title);
        assertEq("item[1] has custom paste ID",
                Integer.valueOf(TerminalActionMode.MENU_ID_TERMINAL_PASTE),
                Integer.valueOf(menu.items.get(1).itemId));
        assertEq("item[1] uses SHOW_AS_ACTION_ALWAYS|WITH_TEXT",
                Integer.valueOf(MenuItem.SHOW_AS_ACTION_ALWAYS | MenuItem.SHOW_AS_ACTION_WITH_TEXT),
                Integer.valueOf(menu.items.get(1).showAsAction));
        assertEq("item[2] is Bagikan", "Bagikan", menu.items.get(2).title);

        // 2. Calling sync again is idempotent (no duplicate)
        assertFalse("second sync is no-op",
                TerminalActionMode.syncPasteMenuItem(menu.proxy, true, true, "Tempel", "Salin"));
        assertEq("still 4 items", Integer.valueOf(4), Integer.valueOf(menu.items.size()));

        // 3. Hidden native Paste item must NOT suppress terminal Paste
        FakeMenu hiddenPasteMenu = new FakeMenu();
        hiddenPasteMenu.addOrdered(100, 0x7f0b0001, 2, "Copy");
        FakeMenuItemData hiddenPaste = hiddenPasteMenu.addOrdered(100, 0x7f0b0009, 3, "Paste");
        hiddenPaste.visible = false;
        hiddenPasteMenu.addOrdered(100, 0x7f0b0002, 5, "Share");
        assertTrue("hidden Paste does not suppress custom terminal Paste",
                TerminalActionMode.syncPasteMenuItem(hiddenPasteMenu.proxy, true, true, "Paste", "Copy"));
        assertTrue("custom Paste inserted",
                hiddenPasteMenu.proxy.findItem(TerminalActionMode.MENU_ID_TERMINAL_PASTE) != null);

        // 4. Visible native Paste item (e.g. editable input) MUST prevent duplicate Paste
        FakeMenu editableMenu = new FakeMenu();
        editableMenu.addOrdered(100, android.R.id.copy, 2, "Copy");
        editableMenu.addOrdered(100, android.R.id.paste, 3, "Paste");
        assertFalse("visible android.R.id.paste suppresses duplicate",
                TerminalActionMode.syncPasteMenuItem(editableMenu.proxy, true, true, "Paste", "Copy"));
        assertTrue("no custom Paste added to editable menu",
                editableMenu.proxy.findItem(TerminalActionMode.MENU_ID_TERMINAL_PASTE) == null);

        FakeMenu chromiumEditableMenu = new FakeMenu();
        chromiumEditableMenu.addOrdered(100, 0x7f0b0001, 2, "Salin");
        chromiumEditableMenu.addOrdered(100, 0x7f0b0009, 3, "Tempel");
        assertFalse("visible Chromium localized Tempel suppresses duplicate",
                TerminalActionMode.syncPasteMenuItem(chromiumEditableMenu.proxy, true, true, "Tempel", "Salin"));
        assertTrue("no custom Paste added when Chromium Tempel visible",
                chromiumEditableMenu.proxy.findItem(TerminalActionMode.MENU_ID_TERMINAL_PASTE) == null);

        // 5. Empty clipboard or inactive context removes previously added custom Paste
        assertTrue("empty clipboard removes custom Paste",
                TerminalActionMode.syncPasteMenuItem(menu.proxy, true, false, "Tempel", "Salin"));
        assertTrue("custom Paste removed on empty clipboard",
                menu.proxy.findItem(TerminalActionMode.MENU_ID_TERMINAL_PASTE) == null);
    }

    private static void testActionModeLifecycleAndClickDispatch() {
        final boolean[] terminalActive = {true};
        final boolean[] hasClip = {true};
        final int[] pasteClicks = {0};
        final int[] delegateClicks = {0};
        final int[] destroyCalls = {0};

        ActionMode.Callback chromiumDelegate = new ActionMode.Callback() {
            @Override
            public boolean onCreateActionMode(ActionMode mode, Menu menu) {
                menu.add(Menu.NONE, android.R.id.copy, 2, "Copy");
                menu.add(Menu.NONE, 9001, 5, "Share");
                return true;
            }

            @Override
            public boolean onPrepareActionMode(ActionMode mode, Menu menu) {
                // Chromium clears and rebuilds menu on every handle drag
                menu.clear();
                menu.add(Menu.NONE, android.R.id.copy, 2, "Copy");
                menu.add(Menu.NONE, 9001, 5, "Share");
                return false;
            }

            @Override
            public boolean onActionItemClicked(ActionMode mode, MenuItem item) {
                delegateClicks[0]++;
                return true;
            }

            @Override
            public void onDestroyActionMode(ActionMode mode) {
                destroyCalls[0]++;
            }
        };

        TerminalActionMode.StateProvider state = new TerminalActionMode.StateProvider() {
            @Override
            public boolean isTerminalContextActive() {
                return terminalActive[0];
            }

            @Override
            public boolean hasClipboardText() {
                return hasClip[0];
            }
        };

        ActionMode.Callback wrapped = TerminalActionMode.wrapPlainCallback(
                chromiumDelegate,
                state,
                new Runnable() {
                    @Override
                    public void run() {
                        pasteClicks[0]++;
                    }
                },
                "Paste",
                "Copy");

        FakeMenu menu = new FakeMenu();
        assertTrue("onCreateActionMode succeeds", wrapped.onCreateActionMode(null, menu.proxy));
        assertTrue("Paste present after create",
                menu.proxy.findItem(TerminalActionMode.MENU_ID_TERMINAL_PASTE) != null);

        // Chromium clears & rebuilds menu in onPrepareActionMode -> wrapper re-injects Paste and returns true
        assertTrue("onPrepareActionMode reports change after menu.clear() rebuild",
                wrapped.onPrepareActionMode(null, menu.proxy));
        MenuItem pasteItem = menu.proxy.findItem(TerminalActionMode.MENU_ID_TERMINAL_PASTE);
        assertTrue("Paste re-added after Chromium menu.clear()", pasteItem != null);
        assertEq("Paste sits between Copy and Share", "Paste", menu.items.get(1).title);

        // Clicking Paste triggers pasteAction and does NOT hit Chromium delegate
        assertTrue("Paste click consumed", wrapped.onActionItemClicked(null, pasteItem));
        assertEq("pasteAction invoked once", Integer.valueOf(1), Integer.valueOf(pasteClicks[0]));
        assertEq("delegate not called for Paste", Integer.valueOf(0), Integer.valueOf(delegateClicks[0]));

        // Clicking Copy delegates cleanly to Chromium
        MenuItem copyItem = menu.proxy.findItem(android.R.id.copy);
        assertTrue("Copy click delegated", wrapped.onActionItemClicked(null, copyItem));
        assertEq("delegate invoked once for Copy", Integer.valueOf(1), Integer.valueOf(delegateClicks[0]));

        // Switching out of terminal before next prepare omits Paste
        terminalActive[0] = false;
        wrapped.onPrepareActionMode(null, menu.proxy);
        assertTrue("Paste absent once terminal context turns false",
                menu.proxy.findItem(TerminalActionMode.MENU_ID_TERMINAL_PASTE) == null);

        wrapped.onDestroyActionMode(null);
        assertEq("onDestroyActionMode delegated", Integer.valueOf(1), Integer.valueOf(destroyCalls[0]));
    }

    private static void testFinishBeforePasteOrdering() {
        final List<String> events = new ArrayList<String>();
        TerminalActionMode.finishAndDispatchPaste(
                new Runnable() {
                    @Override
                    public void run() {
                        events.add("finish");
                    }
                },
                new Runnable() {
                    @Override
                    public void run() {
                        events.add("paste");
                    }
                });
        assertEq("two events recorded", Integer.valueOf(2), Integer.valueOf(events.size()));
        assertEq("finish runs first", "finish", events.get(0));
        assertEq("paste runs second", "paste", events.get(1));

        // Even if mode.finish() throws, paste must still execute
        final int[] pasteAfterThrow = {0};
        TerminalActionMode.finishAndDispatchPaste(
                new Runnable() {
                    @Override
                    public void run() {
                        throw new RuntimeException("simulated finish error");
                    }
                },
                new Runnable() {
                    @Override
                    public void run() {
                        pasteAfterThrow[0]++;
                    }
                });
        assertEq("paste executes even when finish throws",
                Integer.valueOf(1), Integer.valueOf(pasteAfterThrow[0]));
    }

    private static void testClipboardMimePredicate() {
        assertFalse("no clip -> false",
                TerminalActionMode.isClipboardTextMimeType(false, true, true, true));
        assertTrue("clip with null description fallback -> true",
                TerminalActionMode.isClipboardTextMimeType(true, false, false, false));
        assertTrue("text/plain -> true",
                TerminalActionMode.isClipboardTextMimeType(true, true, true, false));
        assertTrue("text/html -> true",
                TerminalActionMode.isClipboardTextMimeType(true, true, false, true));
        assertFalse("image/png or uri-list only -> false",
                TerminalActionMode.isClipboardTextMimeType(true, true, false, false));
    }

    private static Object allocateWithoutConstructor(Class<?> cls) throws Exception {
        Class<?> unsafeCls = Class.forName("sun.misc.Unsafe");
        Field theUnsafe = unsafeCls.getDeclaredField("theUnsafe");
        theUnsafe.setAccessible(true);
        Object unsafe = theUnsafe.get(null);
        Method alloc = unsafeCls.getMethod("allocateInstance", Class.class);
        return alloc.invoke(unsafe, cls);
    }

    private static final class RecordingCallback2 extends ActionMode.Callback2 {
        int createCalls;
        int prepareCalls;
        int clickCalls;
        int destroyCalls;
        int contentRectCalls;

        @Override
        public boolean onCreateActionMode(ActionMode mode, Menu menu) {
            createCalls++;
            menu.add(Menu.NONE, android.R.id.copy, 2, "Copy");
            return true;
        }

        @Override
        public boolean onPrepareActionMode(ActionMode mode, Menu menu) {
            prepareCalls++;
            return false;
        }

        @Override
        public boolean onActionItemClicked(ActionMode mode, MenuItem item) {
            clickCalls++;
            return true;
        }

        @Override
        public void onDestroyActionMode(ActionMode mode) {
            destroyCalls++;
        }

        @Override
        public void onGetContentRect(ActionMode mode, View view, Rect outRect) {
            contentRectCalls++;
        }
    }

    private static void testTerminalCallback2Delegation() throws Exception {
        // Instantiate ActionMode.Callback2 & TerminalCallback2 bypassing android.jar Stub! super ctor
        RecordingCallback2 delegate2 = (RecordingCallback2) allocateWithoutConstructor(RecordingCallback2.class);
        final int[] pasteClicks = {0};
        TerminalActionMode.StateProvider activeState = new TerminalActionMode.StateProvider() {
            @Override
            public boolean isTerminalContextActive() {
                return true;
            }

            @Override
            public boolean hasClipboardText() {
                return true;
            }
        };

        Class<?> cb1Cls = Class.forName("com.agy.ui.webview.TerminalActionMode$TerminalCallback");
        Constructor<?> cb1Ctor = cb1Cls.getDeclaredConstructor(
                ActionMode.Callback.class,
                TerminalActionMode.StateProvider.class,
                Runnable.class,
                String.class,
                String.class);
        cb1Ctor.setAccessible(true);
        Object inner = cb1Ctor.newInstance(delegate2, activeState, new Runnable() {
            @Override
            public void run() {
                pasteClicks[0]++;
            }
        }, "Paste", "Copy");

        Class<?> cb2Cls = Class.forName("com.agy.ui.webview.TerminalActionMode$TerminalCallback2");
        ActionMode.Callback2 wrapped2 = (ActionMode.Callback2) allocateWithoutConstructor(cb2Cls);
        Field delegate2Field = cb2Cls.getDeclaredField("delegate2");
        delegate2Field.setAccessible(true);
        delegate2Field.set(wrapped2, delegate2);
        Field innerField = cb2Cls.getDeclaredField("inner");
        innerField.setAccessible(true);
        innerField.set(wrapped2, inner);

        FakeMenu menu = new FakeMenu();
        assertTrue("TerminalCallback2 onCreateActionMode returns true",
                wrapped2.onCreateActionMode(null, menu.proxy));
        assertEq("delegate2 onCreateActionMode called", Integer.valueOf(1), Integer.valueOf(delegate2.createCalls));
        assertTrue("TerminalCallback2 injects Paste",
                menu.proxy.findItem(TerminalActionMode.MENU_ID_TERMINAL_PASTE) != null);

        wrapped2.onPrepareActionMode(null, menu.proxy);
        assertEq("delegate2 onPrepareActionMode called", Integer.valueOf(1), Integer.valueOf(delegate2.prepareCalls));

        MenuItem pasteItem = menu.proxy.findItem(TerminalActionMode.MENU_ID_TERMINAL_PASTE);
        assertTrue("TerminalCallback2 handles Paste click", wrapped2.onActionItemClicked(null, pasteItem));
        assertEq("TerminalCallback2 pasteAction invoked", Integer.valueOf(1), Integer.valueOf(pasteClicks[0]));
        assertEq("delegate2 not invoked for Paste click", Integer.valueOf(0), Integer.valueOf(delegate2.clickCalls));

        wrapped2.onGetContentRect(null, null, null);
        assertEq("TerminalCallback2 delegates onGetContentRect",
                Integer.valueOf(1), Integer.valueOf(delegate2.contentRectCalls));

        wrapped2.onDestroyActionMode(null);
        assertEq("TerminalCallback2 delegates onDestroyActionMode",
                Integer.valueOf(1), Integer.valueOf(delegate2.destroyCalls));

        // Double-wrap guard preserves TerminalCallback2 identity
        assertTrue("wrapPlainCallback does not double-wrap TerminalCallback2",
                TerminalActionMode.wrapPlainCallback(wrapped2, activeState, null, "Paste", "Copy") == wrapped2);
    }

    private static void testWebViewClientOnPageStartedResetsTerminalContext() throws Exception {
        Constructor<AndroidBridge> bridgeCtor = AndroidBridge.class.getDeclaredConstructor(
                Class.forName("com.agy.bridge.ThemeBridge"));
        bridgeCtor.setAccessible(true);
        AndroidBridge bridge = bridgeCtor.newInstance(new Object[]{null});
        String token = bridge.getBlobBridgeToken();

        bridge.setTerminalContextActive(token, true);
        assertTrue("terminal context active before onPageStarted", bridge.isTerminalContextActive());

        AgyWebViewClient client = (AgyWebViewClient) allocateWithoutConstructor(AgyWebViewClient.class);
        Field bridgeField = AgyWebViewClient.class.getDeclaredField("bridge");
        bridgeField.setAccessible(true);
        bridgeField.set(client, bridge);

        client.onPageStarted(null, "about:blank", null);
        assertFalse("onPageStarted resets terminalContextActive to false", bridge.isTerminalContextActive());
    }

    public static void main(String[] args) throws Exception {
        testAgyWebViewContract();
        testConversationUntouchedWhenInactive();
        testSyncPasteOrderingAndDeduplication();
        testActionModeLifecycleAndClickDispatch();
        testFinishBeforePasteOrdering();
        testClipboardMimePredicate();
        testTerminalCallback2Delegation();
        testWebViewClientOnPageStartedResetsTerminalContext();
        System.out.println("TerminalActionModeTest: ALL " + passed + " ASSERTIONS PASSED");
    }
}
