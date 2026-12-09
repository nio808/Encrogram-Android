package app.encrogram.secured;

import android.content.Context;

import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.Cells.HeaderCell;
import org.telegram.ui.Cells.TextInfoPrivacyCell;
import org.telegram.ui.Cells.TextSettingsCell;
import org.telegram.ui.Components.BulletinFactory;

/**
 * "Open-source licences" (from Secured settings): what Encrogram is built on and where the source is published.
 * Reuse: SecuredBackupScreen's frame and Telegram's HeaderCell, TextSettingsCell and TextInfoPrivacyCell, as
 * SecuredSettingsActivity. The address is only copied; no browser or link preview is ever opened from here.
 */
final class SecuredLicencesActivity extends SecuredBackupScreen {

    @Override
    int titleRes() {
        return R.string.secsafe_lic_title;
    }

    @Override
    void onBuild(Context c) {
        content.setPadding(0, 0, 0, 0);
        final Theme.ResourcesProvider rp = SecuredResourcesProvider.get();

        final TextSettingsCell telegram = new TextSettingsCell(c, rp);
        telegram.setTextAndValue(c.getString(R.string.secsafe_lic_telegram), c.getString(R.string.secsafe_lic_telegram_value), true);
        content.addView(telegram);

        final TextSettingsCell simplex = new TextSettingsCell(c, rp);
        simplex.setTextAndValue(c.getString(R.string.secsafe_lic_simplex), c.getString(R.string.secsafe_lic_simplex_value), false);
        content.addView(simplex);

        final TextInfoPrivacyCell other = new TextInfoPrivacyCell(c, rp);
        other.setText(c.getString(R.string.secsafe_lic_other));
        content.addView(other);

        final HeaderCell header = new HeaderCell(c, rp);
        header.setText(c.getString(R.string.secsafe_lic_source_header));
        content.addView(header);

        final String url = c.getString(R.string.secsafe_lic_url);
        final TextSettingsCell source = new TextSettingsCell(c, rp);
        source.setText(url, false);
        source.setOnClickListener(v -> {
            SecuredSheets.copyToClipboard(c, url, false);
            if (!destroyed && getParentActivity() != null) {
                Kit.showBulletin(this, BulletinFactory.of(this).createCopyBulletin(c.getString(R.string.secsafe_lic_copied), rp));
            }
        });
        content.addView(source);

        final TextInfoPrivacyCell info = new TextInfoPrivacyCell(c, rp);
        info.setText(c.getString(R.string.secsafe_lic_source_info));
        content.addView(info);
    }
}
