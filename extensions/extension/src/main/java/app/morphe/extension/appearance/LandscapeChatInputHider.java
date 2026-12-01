package app.morphe.extension.appearance;

import android.content.Context;
import android.content.res.Configuration;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewParent;

import app.morphe.extension.Utils;
import app.morphe.extension.settings.Settings;
import io.github.bakwudo.uyu.extension.danmaku.ViewDelegates;

/**
 * Hides Twitch 31.3.1's chat message input bar while watching fullscreen (landscape) chat,
 * automatically restoring it when rotating back to portrait or turning the setting off.
 *
 * <p>Verified against Twitch 31.3.1 {@code Lfpx;->V1} ({@code theatre_coordinator.xml}) and
 * {@code Lb00;->m}:
 * <ul>
 *   <li>{@code @id/one_chat_message_input_view_container} (0x7f0b0ded): OneChat input container</li>
 *   <li>{@code @id/input_container} (0x7f0b0ad6): classic chat message input wrapper</li>
 *   <li>{@code @id/message_input} (0x7f0b0c41): message EditText inside input wrapper</li>
 * </ul>
 */
public final class LandscapeChatInputHider {
    private static final String[] VERIFIED_INPUT_CONTAINER_IDS = {
            "one_chat_message_input_view_container",
            "input_container",
    };

    private LandscapeChatInputHider() {}

    public static boolean shouldHide(View view) {
        if (view == null) return false;
        try {
            return Settings.HIDE_LANDSCAPE_CHAT_INPUT.get()
                    && view.getResources().getConfiguration().orientation == Configuration.ORIENTATION_LANDSCAPE;
        } catch (Throwable ignored) {
            return false;
        }
    }

    public static void bindFromDelegate(Object delegate, View messageInput) {
        try {
            View delegateRoot = delegate == null ? null : ViewDelegates.rootView(delegate);
            if (delegateRoot != null) {
                bindInViewTree(delegateRoot);
            }
            if (messageInput != null) {
                View container = resolveInputContainer(delegateRoot, messageInput);
                if (container != null) attach(container);
            }
        } catch (Throwable ignored) {}
    }

    public static void bindInViewTree(View root) {
        if (root == null) return;
        try {
            Context context = root.getContext();
            boolean boundContainer = false;
            for (String name : VERIFIED_INPUT_CONTAINER_IDS) {
                int id = Utils.getResourceId(context, name, "id");
                if (id == 0) continue;
                View container = root.findViewById(id);
                if (container != null && !containsChatList(container)) {
                    attach(container);
                    boundContainer = true;
                }
            }
            if (!boundContainer) {
                int msgInputId = Utils.getResourceId(context, "message_input", "id");
                if (msgInputId != 0) {
                    View msgInput = root.findViewById(msgInputId);
                    if (msgInput != null) {
                        View container = resolveInputContainer(null, msgInput);
                        if (container != null) attach(container);
                    }
                }
            }
        } catch (Throwable ignored) {}
    }

    public static void bindInChatPanel(View chatPanel) {
        if (chatPanel == null) return;
        bindInViewTree(chatPanel);
        View root = chatPanel.getRootView();
        if (root != null && root != chatPanel) {
            Context ctx = root.getContext();
            int oneChatInputId = Utils.getResourceId(ctx, "one_chat_message_input_view_container", "id");
            if (oneChatInputId != 0) {
                View v = root.findViewById(oneChatInputId);
                if (v != null && !containsChatList(v)) attach(v);
            }
        }
    }

    private static View resolveInputContainer(View delegateRoot, View messageInput) {
        if (delegateRoot != null && !containsChatList(delegateRoot)) {
            return delegateRoot;
        }
        Context ctx = messageInput.getContext();
        int inputContainerId = Utils.getResourceId(ctx, "input_container", "id");
        int oneChatInputId = Utils.getResourceId(ctx, "one_chat_message_input_view_container", "id");
        View current = messageInput;
        for (int depth = 0; depth < 6; depth++) {
            ViewParent parent = current.getParent();
            if (!(parent instanceof ViewGroup group)) break;
            if (containsChatList(group)) break;
            int pid = group.getId();
            if ((inputContainerId != 0 && pid == inputContainerId)
                    || (oneChatInputId != 0 && pid == oneChatInputId)) {
                return group;
            }
            current = group;
        }
        return current;
    }

    private static void attach(View container) {
        if (container == null) return;
        HiddenView.attach(container, LandscapeChatInputHider::shouldHide, true);
    }

    private static boolean containsChatList(View view) {
        if (view == null) return false;
        int chatListId = Utils.getResourceId(view.getContext(), "chat_message_recycler_view", "id");
        return chatListId != 0 && view.findViewById(chatListId) != null;
    }
}
