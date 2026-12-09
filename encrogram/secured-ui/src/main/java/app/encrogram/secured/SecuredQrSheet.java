package app.encrogram.secured;

import static org.telegram.messenger.AndroidUtilities.dp;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.view.Gravity;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import com.google.zxing.EncodeHintType;
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel;
import com.google.zxing.qrcode.encoder.ByteMatrix;
import com.google.zxing.qrcode.encoder.Encoder;

import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ActionBar.BottomSheet;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.Components.LayoutHelper;

import java.util.EnumMap;
import java.util.Map;

/**
 * Shows a Secured link as a QR code so two people can connect in person. Only zxing's pure-Java {@link Encoder} sees the
 * link (no network, no Telegram code, unlike QRCodeBottomSheet which reaches FileLog, share intents and the gallery).
 * The sheet has FLAG_SECURE, offers no save or share of the image, and frees the bitmap when it closes. It opens on top
 * of the link sheet instead of replacing it, so a one-time invite is not lost.
 */
final class SecuredQrSheet {

    private static final int QUIET_MODULES = 4;

    private SecuredQrSheet() {}

    static void show(BaseFragment fragment, String link, String title) {
        final Context context = fragment.getParentActivity();
        if (context == null || link == null || link.isEmpty()) return;

        final LinearLayout box = new LinearLayout(context);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setGravity(Gravity.CENTER_HORIZONTAL);
        box.setPadding(dp(20), dp(20), dp(20), dp(24));
        box.addView(Kit.text(context, title, 20, Kit.color(Theme.key_windowBackgroundWhiteBlackText), true),
                LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, Gravity.CENTER_HORIZONTAL));

        final int side = Math.min(dp(280), context.getResources().getDisplayMetrics().widthPixels - dp(80));
        Bitmap bitmap = null;
        try {
            bitmap = render(link, side);
        } catch (Throwable ignored) {
            // fall through to the failure line; never echo the link
        }

        final ImageView image = new ImageView(context);
        if (bitmap != null) {
            image.setImageBitmap(bitmap);
            image.setBackgroundColor(Color.WHITE);
            image.setImportantForAccessibility(ImageView.IMPORTANT_FOR_ACCESSIBILITY_NO);
            final LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(bitmap.getWidth(), bitmap.getHeight());
            lp.gravity = Gravity.CENTER_HORIZONTAL;
            lp.topMargin = dp(16);
            image.setScaleType(ImageView.ScaleType.FIT_XY);
            box.addView(image, lp);
        } else {
            box.addView(Kit.text(context, context.getString(R.string.secqr_failed), 15, Kit.color(Theme.key_text_RedBold), false),
                    LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 16, 0, 0));
        }

        final TextView hint = Kit.text(context, context.getString(R.string.secqr_hint), 14, Kit.color(Theme.key_windowBackgroundWhiteGrayText), false);
        hint.setGravity(Gravity.CENTER);
        box.addView(hint, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 16, 0, 0));

        final BottomSheet.Builder builder = new BottomSheet.Builder(context, false, SecuredResourcesProvider.get());
        builder.setCustomView(box);
        final BottomSheet sheet = builder.create();
        final Bitmap toFree = bitmap;
        sheet.setOnDismissListener(d -> {
            image.setImageDrawable(null);
            if (toFree != null && !toFree.isRecycled()) toFree.recycle();
        });
        // Not fragment.showDialog: that would close the link sheet underneath. Kit remembers it for the passcode's cover.
        if (Kit.showOver(fragment, sheet) == null && toFree != null && !toFree.isRecycled()) toFree.recycle();
    }

    /** Black modules on white with a 4-module quiet zone, error correction M, whole pixels per module. */
    private static Bitmap render(String link, int targetPx) throws Exception {
        final Map<EncodeHintType, Object> hints = new EnumMap<>(EncodeHintType.class);
        hints.put(EncodeHintType.CHARACTER_SET, "UTF-8");
        final ByteMatrix m = Encoder.encode(link, ErrorCorrectionLevel.M, hints).getMatrix();
        final int modules = m.getWidth() + QUIET_MODULES * 2;
        final int scale = Math.max(2, targetPx / modules);
        final int size = modules * scale;
        final int[] pixels = new int[size * size];
        java.util.Arrays.fill(pixels, Color.WHITE);
        for (int y = 0; y < m.getHeight(); y++) {
            for (int x = 0; x < m.getWidth(); x++) {
                if (m.get(x, y) != 1) continue;
                final int px = (x + QUIET_MODULES) * scale, py = (y + QUIET_MODULES) * scale;
                for (int dy = 0; dy < scale; dy++) {
                    java.util.Arrays.fill(pixels, (py + dy) * size + px, (py + dy) * size + px + scale, Color.BLACK);
                }
            }
        }
        final Bitmap bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888);
        bmp.setPixels(pixels, 0, size, 0, 0, size, size);
        return bmp;
    }
}
