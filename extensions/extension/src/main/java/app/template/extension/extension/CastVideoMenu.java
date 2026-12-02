package app.template.extension.extension;

import android.content.Context;
import android.util.Log;

import java.io.ByteArrayOutputStream;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * Adds the entries of the Cast targets to the menu of a video in a list, the sheet that opens
 * from the three dots of a video in the feed, in search results and next to the player.
 *
 * The app builds that menu from a protobuf model. The Morphe YouTube patches already replace
 * the model to complete their queue items, and they run every click on an item past their
 * extension first, so this class is called from those two extension methods and needs no hook
 * in the app of its own. It therefore only works together with the Morphe "Native playlist
 * queue" patch. The model is read and written at the wire level, with the field numbers of the
 * menu renderer of the app, because the generated classes of the app are obfuscated.
 *
 * An added item carries its action and the video in a field the app does not know. The app
 * keeps unknown fields when it copies and serializes the model, which is how the click finds
 * them again.
 */
@SuppressWarnings("unused")
public final class CastVideoMenu {
    private static final String TAG = "CastVideoMenu";

    /** Values of the icon enum of the app. */
    static final int ICON_SHARE = 48;
    static final int ICON_ADD_TO_REMOTE_QUEUE = 63;
    static final int ICON_TV = 473;
    static final int ICON_QUEUE_MUSIC = 520;
    static final int ICON_SPEAKER = 923;

    // MenuRenderer
    private static final int MENU_ITEMS = 1;
    // MenuItem
    private static final int ITEM_SERVICE_RENDERER = 66441155;
    // MenuServiceItemRenderer, the other item renderers use the same numbers for these fields.
    private static final int RENDERER_TEXT = 1;
    private static final int RENDERER_ICON = 2;
    private static final int RENDERER_ENDPOINT = 3;
    // Text
    private static final int TEXT_SIMPLE_TEXT = 4;
    // Icon
    private static final int ICON_TYPE = 1;
    /**
     * Not a field of the app. Holds "action key, new line, video id" in the endpoint of an
     * added item. Field numbers end at 536870911.
     */
    private static final int ENDPOINT_CAST_ACTION = 520101001;

    private static final int WIRE_VARINT = 0;
    private static final int WIRE_FIXED64 = 1;
    private static final int WIRE_LENGTH = 2;
    private static final int WIRE_FIXED32 = 5;

    private static final String MESSAGE_LITE = "com.google.protobuf.MessageLite";
    private static final String MORPHE_FLYOUT_UTILS = "app.morphe.extension.youtube.patches.utils.FlyoutUtils";
    /** Method the Morphe patches add to the menu renderer of the app to parse a replaced model. */
    private static final String MORPHE_PARSE_MENU = "patch_parseQueueFlyout";

    /** A field of a message: its number, wire type, value, and the bytes it takes up. */
    private static final class Field {
        int number;
        int wireType;
        long varint;
        byte[] data;
        int start;
        int end;
    }

    private CastVideoMenu() {
    }

    /**
     * Injection point. Called with the menu model the Morphe extension returns to the app.
     *
     * @return the model with the entries of the Cast targets added, or the same model.
     */
    public static Object addItems(Object menu) {
        try {
            if (menu == null || !TubeBeamCast.isEnabled() && !HomeAudioCast.isEnabled()) {
                return menu;
            }
            Context context = CastButton.currentApplication();
            String videoId = flyoutVideoId();
            if (context == null || videoId.isEmpty()) {
                return menu;
            }
            List<CastButton.Entry> entries = CastButton.targetEntries(context, videoId, false);
            if (entries.isEmpty()) {
                return menu;
            }

            byte[] original = toByteArray(menu);
            if (containsAddedItem(original)) {
                return menu;
            }
            byte[] completed = insertItems(original, entries, videoId);

            Method parse = menu.getClass().getMethod(MORPHE_PARSE_MENU, byte[].class);
            Object parsed = parse.invoke(menu, (Object) completed);
            return parsed == null ? menu : parsed;
        } catch (Throwable t) {
            Log.w(TAG, "Could not add the items to the video menu", t);
            return menu;
        }
    }

    /**
     * Injection point. Called with the item of the menu that was clicked.
     *
     * @return what to run instead of the click of the app, or null if the item is not one of
     *         the added items.
     */
    public static Runnable getItemAction(Object item) {
        try {
            if (item == null || !TubeBeamCast.isEnabled() && !HomeAudioCast.isEnabled()) {
                return null;
            }
            String marker = findMarker(toByteArray(item));
            if (marker == null) {
                return null;
            }
            int separator = marker.indexOf('\n');
            if (separator < 0) {
                return null;
            }
            String key = marker.substring(0, separator);
            String videoId = marker.substring(separator + 1);

            Context context = CastButton.currentApplication();
            if (context == null || videoId.isEmpty()) {
                return null;
            }
            for (CastButton.Entry entry : CastButton.targetEntries(context, videoId, false)) {
                if (entry.key.equals(key)) {
                    return () -> {
                        try {
                            entry.action.run();
                        } catch (Throwable t) {
                            Log.w(TAG, "Entry failed: " + key, t);
                        }
                    };
                }
            }
            // The target was turned off while the menu was open. The click is still ours.
            return () -> { };
        } catch (Throwable t) {
            Log.w(TAG, "Could not read the clicked item", t);
            return null;
        }
    }

    /**
     * @return the id of the video the menu belongs to, which the Morphe patches track, or an
     *         empty string for the menu of something else, such as a playlist or a channel.
     */
    private static String flyoutVideoId() throws Exception {
        Object videoId = Class.forName(MORPHE_FLYOUT_UTILS).getMethod("getFlyoutVideoId").invoke(null);
        return videoId == null ? "" : (String) videoId;
    }

    private static byte[] toByteArray(Object message) throws Exception {
        return (byte[]) Class.forName(MESSAGE_LITE).getMethod("toByteArray").invoke(message);
    }

    //
    // Menu model.
    //

    /**
     * @return the menu with one item per entry, placed after the Share item if the menu has
     *         one, at the end otherwise.
     */
    static byte[] insertItems(byte[] menu, List<CastButton.Entry> entries, String videoId) {
        ByteArrayOutputStream items = new ByteArrayOutputStream();
        for (CastButton.Entry entry : entries) {
            writeLength(items, MENU_ITEMS, item(entry, videoId));
        }

        int insertAt = menu.length;
        for (Field field : fields(menu)) {
            if (field.number == MENU_ITEMS && field.wireType == WIRE_LENGTH && iconOf(field.data) == ICON_SHARE) {
                insertAt = field.end;
                break;
            }
        }

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write(menu, 0, insertAt);
        out.write(items.toByteArray(), 0, items.size());
        out.write(menu, insertAt, menu.length - insertAt);
        return out.toByteArray();
    }

    private static byte[] item(CastButton.Entry entry, String videoId) {
        ByteArrayOutputStream text = new ByteArrayOutputStream();
        writeLength(text, TEXT_SIMPLE_TEXT, entry.label.getBytes(StandardCharsets.UTF_8));

        ByteArrayOutputStream icon = new ByteArrayOutputStream();
        writeVarintField(icon, ICON_TYPE, entry.icon);

        ByteArrayOutputStream endpoint = new ByteArrayOutputStream();
        writeLength(endpoint, ENDPOINT_CAST_ACTION,
                (entry.key + "\n" + videoId).getBytes(StandardCharsets.UTF_8));

        ByteArrayOutputStream renderer = new ByteArrayOutputStream();
        writeLength(renderer, RENDERER_TEXT, text.toByteArray());
        writeLength(renderer, RENDERER_ICON, icon.toByteArray());
        writeLength(renderer, RENDERER_ENDPOINT, endpoint.toByteArray());

        ByteArrayOutputStream item = new ByteArrayOutputStream();
        writeLength(item, ITEM_SERVICE_RENDERER, renderer.toByteArray());
        return item.toByteArray();
    }

    /**
     * @return the icon of a menu item, whichever renderer it uses, or -1.
     */
    private static int iconOf(byte[] item) {
        for (Field renderer : fields(item)) {
            if (renderer.wireType != WIRE_LENGTH) {
                continue;
            }
            for (Field field : fields(renderer.data)) {
                if (field.number == RENDERER_ICON && field.wireType == WIRE_LENGTH) {
                    for (Field icon : fields(field.data)) {
                        if (icon.number == ICON_TYPE && icon.wireType == WIRE_VARINT) {
                            return (int) icon.varint;
                        }
                    }
                }
            }
        }
        return -1;
    }

    private static boolean containsAddedItem(byte[] menu) {
        for (Field field : fields(menu)) {
            if (field.number == MENU_ITEMS && field.wireType == WIRE_LENGTH && findMarker(field.data) != null) {
                return true;
            }
        }
        return false;
    }

    /**
     * @return the action and video of an added menu item, or null for any other item.
     */
    static String findMarker(byte[] item) {
        for (Field renderer : fields(item)) {
            if (renderer.number != ITEM_SERVICE_RENDERER || renderer.wireType != WIRE_LENGTH) {
                continue;
            }
            for (Field field : fields(renderer.data)) {
                if (field.number != RENDERER_ENDPOINT || field.wireType != WIRE_LENGTH) {
                    continue;
                }
                for (Field marker : fields(field.data)) {
                    if (marker.number == ENDPOINT_CAST_ACTION && marker.wireType == WIRE_LENGTH) {
                        return new String(marker.data, StandardCharsets.UTF_8);
                    }
                }
            }
        }
        return null;
    }

    //
    // Protobuf wire format.
    //

    /**
     * @return the fields of a message in order. Reading stops without an error at bytes that
     *         are not a message, so a caller that looks for a field simply does not find it.
     */
    private static List<Field> fields(byte[] message) {
        List<Field> fields = new ArrayList<>();
        int[] position = {0};
        try {
            while (position[0] < message.length) {
                Field field = new Field();
                field.start = position[0];
                long key = readVarint(message, position);
                field.number = (int) (key >>> 3);
                field.wireType = (int) (key & 7);
                if (field.number == 0) {
                    break;
                }
                if (field.wireType == WIRE_VARINT) {
                    field.varint = readVarint(message, position);
                } else if (field.wireType == WIRE_FIXED64) {
                    position[0] += 8;
                } else if (field.wireType == WIRE_FIXED32) {
                    position[0] += 4;
                } else if (field.wireType == WIRE_LENGTH) {
                    long length = readVarint(message, position);
                    if (length < 0 || length > message.length - position[0]) {
                        break;
                    }
                    field.data = new byte[(int) length];
                    System.arraycopy(message, position[0], field.data, 0, (int) length);
                    position[0] += (int) length;
                } else {
                    break;
                }
                if (position[0] > message.length) {
                    break;
                }
                field.end = position[0];
                fields.add(field);
            }
        } catch (IndexOutOfBoundsException e) {
            // Truncated or not a message. The fields read so far are returned.
        }
        return fields;
    }

    private static long readVarint(byte[] data, int[] position) {
        long value = 0;
        for (int shift = 0; shift < 64; shift += 7) {
            byte b = data[position[0]++];
            value |= (long) (b & 0x7F) << shift;
            if ((b & 0x80) == 0) {
                return value;
            }
        }
        throw new IndexOutOfBoundsException("varint too long");
    }

    private static void writeVarint(ByteArrayOutputStream out, long value) {
        while ((value & ~0x7FL) != 0) {
            out.write((int) ((value & 0x7F) | 0x80));
            value >>>= 7;
        }
        out.write((int) value);
    }

    private static void writeLength(ByteArrayOutputStream out, int number, byte[] data) {
        writeVarint(out, ((long) number << 3) | WIRE_LENGTH);
        writeVarint(out, data.length);
        out.write(data, 0, data.length);
    }

    private static void writeVarintField(ByteArrayOutputStream out, int number, long value) {
        writeVarint(out, ((long) number << 3) | WIRE_VARINT);
        writeVarint(out, value);
    }
}
