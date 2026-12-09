package app.encrogram.secured;

import static org.telegram.messenger.AndroidUtilities.dp;

import android.content.Context;
import android.content.Intent;
import android.graphics.Bitmap;
import android.view.Gravity;
import android.widget.LinearLayout;
import android.text.InputType;
import android.util.TypedValue;
import android.view.View;
import android.view.inputmethod.EditorInfo;
import android.widget.EditText;
import android.widget.FrameLayout;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.ui.ActionBar.AlertDialog;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.Cells.HeaderCell;
import org.telegram.ui.Cells.TextInfoPrivacyCell;
import org.telegram.ui.Cells.TextSettingsCell;
import org.telegram.ui.Components.AvatarDrawable;
import org.telegram.ui.Components.BulletinFactory;
import org.telegram.ui.Components.LayoutHelper;
import org.telegram.ui.Components.RadialProgressView;

import app.encrogram.core.api.MediaPreview;
import app.encrogram.core.api.MediaStorage;
import app.encrogram.core.api.SecuredError;
import app.encrogram.core.api.SecuredProfile;
import app.encrogram.core.api.SecuredResult;

/**
 * Secured settings (from the list's menu): the display name (tap to edit) and the recovery phrase screen.
 * Reuse: the backup screen's frame (SecuredBackupScreen) and Telegram's HeaderCell, TextSettingsCell and
 * TextInfoPrivacyCell on the Secured ResourcesProvider. Only engine calls; nothing from Telegram's network.
 */
final class SecuredSettingsActivity extends SecuredBackupScreen {

    private static final int REQUEST_PHOTO = 0x5EC3;
    private static final int[] KEEP_DAYS = {3, 7, 30, 0};   // 0 = forever

    private String error;
    private boolean photoBusy;
    private boolean deleting;
    private AlertDialog deleteProgress;   // D8: shown from the final Delete until the engine answers, on every outcome
    private MediaPreview shownPreview;
    private Bitmap shownBitmap;
    private String storageText;   // null while loading
    // B7 "Keep messages": asked once per screen; hidden when the engine can't (yet) do it.
    private static final int[] KEEP_MSG_DAYS = {365, 30, 7, 0};   // 0 = forever
    private static final int MSG_NOT_ASKED = 0, MSG_ASKING = 1, MSG_LOADED = 2, MSG_UNAVAILABLE = 3;
    private int msgKeepState = MSG_NOT_ASKED;
    private Integer msgKeepDays;   // null = forever; valid in MSG_LOADED
    private boolean msgKeepBusy;

    @Override
    int titleRes() {
        return R.string.sec_set_title;
    }

    @Override
    void onBuild(Context context) {
        content.setPadding(0, 0, 0, 0);
        refresh();
    }

    @Override
    public void onResume() {
        super.onResume();
        refresh();
    }

    private String currentName() {
        try {
            final SecuredProfile p = engine != null ? engine.profile() : null;
            return p != null ? p.getDisplayName() : "";
        } catch (Throwable t) {
            return "";
        }
    }

    private void refresh() {
        if (fragmentView == null || content == null) return;
        final Context c = fragmentView.getContext();
        final Theme.ResourcesProvider rp = SecuredResourcesProvider.get();
        content.removeAllViews();

        content.addView(photoBlock(c, rp));

        final HeaderCell profileHeader = new HeaderCell(c, rp);
        profileHeader.setText(c.getString(R.string.sec_set_profile));
        content.addView(profileHeader);

        final TextSettingsCell name = new TextSettingsCell(c, rp);
        name.setTextAndValue(c.getString(R.string.sec_set_name), currentName(), false);
        name.setOnClickListener(v -> SecuredPlanGate.ensureUnlocked(this, () -> editName(c)));   // locked: the code sheet, then the edit
        content.addView(name);

        final TextInfoPrivacyCell info = new TextInfoPrivacyCell(c, rp);
        info.setText(error != null ? error : c.getString(R.string.sec_set_name_info));
        content.addView(info);

        final TextSettingsCell myLink = new TextSettingsCell(c, rp);   // P14b: one reusable link; requests wait for you
        myLink.setText(c.getString(R.string.secmy_title), false);
        myLink.setOnClickListener(v -> SecuredPlanGate.ensureUnlocked(this, () -> presentFragment(new SecuredMyLinkActivity())));
        content.addView(myLink);

        if (SecuredUi.planRequired()) {   // hidden until this build has a paid gate, like the Privacy policy row
            final TextSettingsCell planRow = new TextSettingsCell(c, rp);
            planRow.setTextAndValue(c.getString(R.string.secplan_row_title), planValue(c), false);
            planRow.setOnClickListener(v -> presentFragment(new SecuredPlanActivity()));
            content.addView(planRow);
        }

        final TextSettingsCell backup = new TextSettingsCell(c, rp);
        backup.setText(c.getString(R.string.sec_bk_menu), false);
        backup.setOnClickListener(v -> presentFragment(new SecuredBackupSettingsActivity()));
        content.addView(backup);

        addLock(c, rp);

        if (!SecuredPlanGate.isLocked(engine)) addStorage(c, rp);   // locked: the engine cannot read or change storage

        final TextSettingsCell diag = new TextSettingsCell(c, rp);
        diag.setText(c.getString(R.string.sec_r2d_row), false);
        diag.setOnClickListener(v -> presentFragment(new SecuredDiagnosticsActivity()));
        content.addView(diag);

        addAbout(c, rp);
    }

    /** The short status next to "Plan". */
    private static String planValue(Context c) {
        final app.encrogram.core.api.PlanStatus status = SecuredUi.planStatus();
        switch (SecuredPlanState.rowOf(status)) {
            case ACTIVE:
                return c.getString(R.string.secplan_row_active);
            case WORKS_UNTIL:   // the date and format of the Plan screen's grace line
                return c.getString(R.string.secplan_row_grace, SecuredBackupScreen.when(c, status.getGraceEndsAtMs()));
            case ENDED:
                return c.getString(R.string.secplan_row_ended);
            default:
                return c.getString(R.string.secplan_row_none);
        }
    }

    private final app.encrogram.core.api.PlanListener planListener = status -> {
        if (!destroyed) refresh();
    };

    /** The passcode changed (set, removed, duress, lock after): the "Lock" rows follow. Not while covered: nothing to see. */
    private final app.encrogram.core.api.LockListener lockListener = status -> {
        if (!destroyed && !covered()) refresh();
    };

    @Override
    public boolean onFragmentCreate() {
        SecuredUi.addPlanListener(planListener);
        SecuredUi.addLockListener(lockListener);
        return super.onFragmentCreate();
    }

    @Override
    void onUnlocked() {
        refresh();   // the storage figures and the profile were refused while covered
    }

    // ---- lock (owner, 7 December 2026) --------------------------------------------------------------------------

    /** "Lock": Passcode (On / Off), Lock after and Duress code (On / Off); the rows SecuredLockState gives. Hidden with no lock in this build. */
    private void addLock(Context c, Theme.ResourcesProvider rp) {
        final app.encrogram.core.api.LockStatus s = SecuredUi.lockStatus();
        if (!SecuredLockState.shows(SecuredLockState.Row.PASSCODE, s)) return;
        final HeaderCell h = new HeaderCell(c, rp);
        h.setText(c.getString(R.string.seclock_section));
        content.addView(h);

        final boolean showsLockAfter = SecuredLockState.shows(SecuredLockState.Row.LOCK_AFTER, s);
        final boolean showsDuress = SecuredLockState.shows(SecuredLockState.Row.DURESS, s);
        final TextSettingsCell passcode = new TextSettingsCell(c, rp);
        passcode.setTextAndValue(c.getString(R.string.seclock_passcode),
                c.getString(SecuredLockState.passcodeOn(s) ? R.string.seclock_on : R.string.seclock_off), showsLockAfter || showsDuress);
        lockRow(passcode, SecuredLockState.enabled(SecuredLockState.Row.PASSCODE, s),
                () -> presentFragment(new SecuredPasscodeActivity(SecuredPasscodeActivity.Mode.PASSCODE)));
        content.addView(passcode);

        if (showsLockAfter) {
            final TextSettingsCell after = new TextSettingsCell(c, rp);
            after.setTextAndValue(c.getString(R.string.seclock_lock_after), lockAfterLabel(c, s.getLockAfterSeconds()), showsDuress);
            lockRow(after, SecuredLockState.enabled(SecuredLockState.Row.LOCK_AFTER, s), () -> chooseLockAfter(c));
            content.addView(after);
        }
        if (showsDuress) {
            final TextSettingsCell duress = new TextSettingsCell(c, rp);
            duress.setTextAndValue(c.getString(R.string.seclock_duress),
                    c.getString(SecuredLockState.duressOn(s) ? R.string.seclock_on : R.string.seclock_off), false);
            lockRow(duress, SecuredLockState.enabled(SecuredLockState.Row.DURESS, s),
                    () -> presentFragment(new SecuredPasscodeActivity(SecuredPasscodeActivity.Mode.DURESS)));
            content.addView(duress);
        }
        final TextInfoPrivacyCell info = new TextInfoPrivacyCell(c, rp);
        info.setText(c.getString(R.string.seclock_passcode_about));
        content.addView(info);
    }

    private static void lockRow(TextSettingsCell cell, boolean live, Runnable onTap) {
        cell.setEnabled(live);
        cell.setAlpha(live ? 1f : 0.6f);
        cell.setOnClickListener(live ? v -> onTap.run() : null);
    }

    /** "At once" or "N minutes", from the value itself ({@link SecuredLockState#lockAfterMinutes}): any choice the lock offers gets its label. */
    private static String lockAfterLabel(Context c, int seconds) {
        final int minutes = SecuredLockState.lockAfterMinutes(seconds);
        return minutes == 0 ? c.getString(R.string.seclock_at_once)
                : c.getResources().getQuantityString(R.plurals.seclock_minutes, minutes, minutes);
    }

    private void chooseLockAfter(Context c) {
        final app.encrogram.core.api.SecuredLock lock = SecuredUi.lock();
        if (lock == null) return;
        final java.util.List<Integer> choices = app.encrogram.core.api.SecuredLock.LOCK_AFTER_CHOICES;
        final CharSequence[] labels = new CharSequence[choices.size()];
        for (int i = 0; i < labels.length; i++) labels[i] = lockAfterLabel(c, choices.get(i));
        final AlertDialog.Builder b = new AlertDialog.Builder(c, SecuredResourcesProvider.get());
        b.setTitle(c.getString(R.string.seclock_lock_after));
        b.setItems(labels, (d, which) -> {
            try {
                lock.setLockAfter(choices.get(which), result -> {
                    if (destroyed) return;
                    if (result instanceof SecuredResult.Err) toast(errorText(c, ((SecuredResult.Err) result).getError()));
                    refresh();
                });
            } catch (Throwable t) {
                toast(c.getString(R.string.sec_bk_err_unknown));
            }
        });
        b.setNegativeButton(c.getString(R.string.sec_bs_cancel), null);
        Kit.show(this, b.create());
    }

    // ---- terms, licences, version, delete profile -------------------------------------------------------------

    private void addAbout(Context c, Theme.ResourcesProvider rp) {
        final HeaderCell h = new HeaderCell(c, rp);
        h.setText(c.getString(R.string.secsafe_set_about));
        content.addView(h);

        final TextSettingsCell terms = new TextSettingsCell(c, rp);
        terms.setText(c.getString(R.string.secsafe_set_terms), true);
        terms.setOnClickListener(v -> SecuredTermsSheet.showReadOnly(this));
        content.addView(terms);

        final String privacyUrl = SecuredUi.privacyUrl();
        if (privacyUrl != null) {   // Play: the privacy policy must be reachable in the app; opens in the user's browser
            final TextSettingsCell privacy = new TextSettingsCell(c, rp);
            privacy.setText(c.getString(R.string.secsafe_set_privacy), true);
            privacy.setOnClickListener(v -> openPrivacyPolicy(privacyUrl));
            content.addView(privacy);
        }

        final TextSettingsCell licences = new TextSettingsCell(c, rp);
        licences.setText(c.getString(R.string.secsafe_set_licences), true);
        licences.setOnClickListener(v -> presentFragment(new SecuredLicencesActivity()));
        content.addView(licences);

        if (SecuredAbuseSheet.available()) {   // opens the user's mail app; hidden while the build has no report address
            final TextSettingsCell feedback = new TextSettingsCell(c, rp);
            feedback.setText(c.getString(R.string.secabuse_feedback_row), true);
            feedback.setOnClickListener(v -> SecuredAbuseSheet.showFeedback(this));
            content.addView(feedback);
        }

        final TextSettingsCell version = new TextSettingsCell(c, rp);
        version.setTextAndValue(c.getString(R.string.secsafe_set_version), versionText(c), false);
        content.addView(version);

        final TextInfoPrivacyCell gap = new TextInfoPrivacyCell(c, rp);
        gap.setText("");
        content.addView(gap);

        final TextSettingsCell delete = new TextSettingsCell(c, rp);
        delete.setText(c.getString(R.string.secsafe_delete_row), false);
        delete.setTextColor(Kit.color(Theme.key_text_RedBold));
        delete.setOnClickListener(v -> confirmDeleteProfile(c));
        content.addView(delete);
    }

    /** Same path as "Open link?" in chats (never Telegram's Browser); with no browser, the address is shown instead. */
    private void openPrivacyPolicy(String url) {
        final android.app.Activity activity = getParentActivity();
        if (activity == null) return;
        if (!SecuredSheets.openOutside(activity, android.net.Uri.parse(url))) {
            Kit.showBulletin(this, BulletinFactory.of(this).createErrorBulletin(activity.getString(R.string.secsafe_privacy_no_browser, url),
                    SecuredResourcesProvider.get()));
        }
    }

    /** Version name and code of our own package, read from the package manager (no Telegram call). */
    private static String versionText(Context c) {
        try {
            final android.content.pm.PackageInfo info = c.getPackageManager().getPackageInfo(c.getPackageName(), 0);
            final long code = android.os.Build.VERSION.SDK_INT >= 28 ? info.getLongVersionCode() : info.versionCode;
            return c.getString(R.string.secsafe_version_value, info.versionName != null ? info.versionName : "", code);
        } catch (Throwable t) {
            return c.getString(R.string.sec_r2s_unknown);
        }
    }

    /** Step one: what is deleted. Step two: a second "Delete". Then the engine; on success back to the Secured list. */
    private void confirmDeleteProfile(Context c) {
        if (engine == null || deleting) return;   // a run is already going: the row does nothing
        final AlertDialog.Builder first = new AlertDialog.Builder(c, SecuredResourcesProvider.get());
        first.setTitle(c.getString(R.string.secsafe_delete_title));
        first.setMessage(c.getString(R.string.secsafe_delete_text));
        first.setNegativeButton(c.getString(R.string.sec_bs_cancel), null);
        first.setPositiveButton(c.getString(R.string.secsafe_delete_continue), (d, w) -> {
            final AlertDialog.Builder second = new AlertDialog.Builder(c, SecuredResourcesProvider.get());
            second.setTitle(c.getString(R.string.secsafe_delete_confirm_title));
            second.setMessage(c.getString(R.string.secsafe_delete_confirm_text));
            second.setNegativeButton(c.getString(R.string.sec_bs_cancel), null);
            second.setPositiveButton(c.getString(R.string.secsafe_delete_confirm), (d2, w2) -> deleteProfile(c, false));
            final AlertDialog dialog2 = second.create();
            Kit.show(this, dialog2);
            dialog2.redPositive();
        });
        final AlertDialog dialog = first.create();
        Kit.show(this, dialog);
        dialog.redPositive();
    }

    /** D8: the whole run is one pair, {@link #beginDelete} then {@link #endDelete}, so no path leaves the dialog up or the row locked. */
    private void deleteProfile(Context c, boolean linkMayStay) {
        if (engine == null || deleting) return;
        beginDelete(c);
        try {
            engine.deleteSecured(linkMayStay, result -> ui(() -> {
                endDelete();
                // P11: an error can still mean the profile is gone (only a copy on the server stayed, and the message
                // says so). The engine decides, not the error: no profile left (SecuredScreenState.wiped) means this phone is wiped.
                final boolean wiped = SecuredScreenState.wiped(engine.state(), engine.profile() != null);
                if (result instanceof SecuredResult.Err) {
                    final String why = errorText(c, ((SecuredResult.Err) result).getError());
                    if (!wiped) {
                        if (destroyed) return;
                        final SecuredError.Kind kind = ((SecuredResult.Err) result).getError().getKind();
                        if (kind == SecuredError.Kind.LINK_NOT_CONFIRMED) {
                            confirmLinkMayStay(c, null);   // the profile wasn't deleted: the user picks again or deletes anyway
                        } else if (kind == SecuredError.Kind.NEEDS_PLAN) {
                            confirmLinkMayStay(c, why);    // locked: the link can't be removed from our server now; the engine's sentence says so
                        } else {
                            toast(c.getString(R.string.secsafe_delete_failed, why));
                        }
                        return;
                    }
                    toast(c.getString(R.string.secsafe_delete_partly, why));
                }
                // The UI's own per-profile traces go with the data, as after "Reset Secured".
                SecuredBackupUi.forget(c);
                SecuredEmojiPanel.forgetRecents(c);
                SecuredUi.clearDrafts();
                if (!destroyed) finishFragment();   // the list below sees NEEDS_PROFILE and shows profile creation
            }));
        } catch (Throwable t) {
            endDelete();
            toast(c.getString(R.string.secsafe_delete_failed, c.getString(R.string.sec_bk_err_unknown)));
        }
    }

    /** Delete stopped because the personal link couldn't be proven gone. Both buttons run {@link #deleteProfile} again. */
    /** @param lockedWhy null: the link couldn't be proven gone (Try again is offered). Else the engine's sentence for a locked Secured, where trying again can't help. */
    private void confirmLinkMayStay(Context c, String lockedWhy) {
        final AlertDialog.Builder b = new AlertDialog.Builder(c, SecuredResourcesProvider.get());
        b.setTitle(c.getString(R.string.secsafe_link_title));
        b.setMessage(lockedWhy != null ? lockedWhy : c.getString(R.string.secsafe_link_text));
        b.setNeutralButton(c.getString(R.string.sec_bs_cancel), null);
        if (lockedWhy == null) b.setNegativeButton(c.getString(R.string.secsafe_link_retry), (d, w) -> deleteProfile(c, false));
        b.setPositiveButton(c.getString(R.string.secsafe_link_anyway), (d, w) -> deleteProfile(c, true));
        final AlertDialog dialog = b.create();
        Kit.show(this, dialog);
        dialog.redPositive();
    }

    /** Locks the row and shows "Deleting... this can take up to a minute". Not cancelable: Back does nothing until it ends. */
    private void beginDelete(Context c) {
        deleting = true;
        if (destroyed || getParentActivity() == null) return;
        final LinearLayout row = new LinearLayout(c);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(dp(24), dp(8), dp(24), dp(8));
        final RadialProgressView spinner = new RadialProgressView(c, SecuredResourcesProvider.get());
        spinner.setSize(dp(28));
        spinner.setProgressColor(SecuredResourcesProvider.accentFill());
        row.addView(spinner, LayoutHelper.createLinear(40, 40, 0, 0, 16, 0));
        row.addView(Kit.text(c, c.getString(R.string.secsafe_deleting_text), 15, Kit.color(Theme.key_dialogTextBlack), false),
                LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f));
        final AlertDialog.Builder b = new AlertDialog.Builder(c, SecuredResourcesProvider.get());
        b.setTitle(c.getString(R.string.secsafe_deleting_title));
        b.setView(row);
        final AlertDialog d = b.create();
        d.setCanCancel(false);
        d.setCancelable(false);
        d.setCanceledOnTouchOutside(false);
        deleteProgress = d;
        Kit.show(this, d);
    }

    /** Safe to call more than once and from any outcome. */
    private void endDelete() {
        deleting = false;
        final AlertDialog d = deleteProgress;
        deleteProgress = null;
        if (d != null) {
            try {
                d.dismiss();
            } catch (Throwable ignored) {
            }
        }
    }

    @Override
    public void onFragmentDestroy() {
        SecuredUi.removePlanListener(planListener);
        SecuredUi.removeLockListener(lockListener);
        // Normally the engine's answer ends the run; if the screen goes first, the dialog must not outlive it.
        final AlertDialog d = deleteProgress;
        deleteProgress = null;
        if (d != null) {
            try {
                d.dismiss();
            } catch (Throwable ignored) {
            }
        }
        super.onFragmentDestroy();
    }

    // ---- profile photo ---------------------------------------------------------------------------------------

    private MediaPreview currentAvatar() {
        try {
            final SecuredProfile p = engine != null ? engine.profile() : null;
            return p != null ? p.getAvatar() : null;
        } catch (Throwable t) {
            return null;
        }
    }

    private View photoBlock(Context c, Theme.ResourcesProvider rp) {
        final MediaPreview av = currentAvatar();
        if (av == null) {
            shownPreview = null;
            shownBitmap = null;
        } else if (!av.equals(shownPreview)) {
            shownPreview = av;
            shownBitmap = MediaBitmaps.decodePreview(av, AvatarImage.SIZE, AvatarImage.SIZE);   // bounded, uncached
        }
        final LinearLayout box = new LinearLayout(c);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setBackgroundColor(Kit.color(Theme.key_windowBackgroundWhite));
        final AvatarDrawable fallback = new AvatarDrawable(rp);
        Kit.setAvatar(fallback, 0, currentName());
        final AvatarImage.CircleView photo = new AvatarImage.CircleView(c, fallback);
        photo.setPhoto(shownBitmap);
        box.addView(photo, LayoutHelper.createLinear(96, 96, Gravity.CENTER_HORIZONTAL, 0, 20, 0, 12));

        final TextSettingsCell set = new TextSettingsCell(c, rp);
        set.setText(c.getString(R.string.sec_r2s_set_photo), shownBitmap != null);
        set.setOnClickListener(v -> pickPhoto(c));
        box.addView(set);
        if (shownBitmap != null) {
            final TextSettingsCell remove = new TextSettingsCell(c, rp);
            remove.setText(c.getString(R.string.sec_r2s_remove_photo), false);
            remove.setTextColor(Kit.color(Theme.key_text_RedBold));
            remove.setOnClickListener(v -> storePhoto(c, null));
            box.addView(remove);
        }
        final TextInfoPrivacyCell info = new TextInfoPrivacyCell(c, rp);
        info.setText(c.getString(R.string.sec_r2s_photo_info));
        box.addView(info);
        return box;
    }

    private void pickPhoto(Context c) {
        if (engine == null || photoBusy) return;
        SecuredPlanGate.ensureUnlocked(this, () -> openPhotoPicker(c));   // a new photo goes to contacts: needs a plan
    }

    private void openPhotoPicker(Context c) {
        if (destroyed || photoBusy) return;
        try {
            startActivityForResult(AvatarImage.pickIntent(), REQUEST_PHOTO);
        } catch (RuntimeException e) {
            toast(c.getString(R.string.sec_r2s_no_picker));
        }
    }

    @Override
    public void onActivityResultFragment(int requestCode, int resultCode, Intent data) {
        super.onActivityResultFragment(requestCode, resultCode, data);
        if (requestCode != REQUEST_PHOTO || destroyed || fragmentView == null || photoBusy) return;
        if (resultCode != android.app.Activity.RESULT_OK || data == null || data.getData() == null) return;
        final Context c = fragmentView.getContext();
        photoBusy = true;
        AvatarImage.prepare(c, data.getData(), jpeg -> {
            if (destroyed) {
                photoBusy = false;
                return;
            }
            if (jpeg == null) {
                photoBusy = false;
                toast(c.getString(R.string.sec_r2s_photo_failed));
            } else {
                storePhoto(c, jpeg);
            }
        });
    }

    private void storePhoto(Context c, byte[] jpeg) {
        if (engine == null) return;
        photoBusy = true;
        try {
            engine.setProfilePhoto(jpeg, result -> ui(() -> {
                photoBusy = false;
                if (destroyed) return;
                if (result instanceof SecuredResult.Err) toastError(c, ((SecuredResult.Err) result).getError());
                refresh();
            }));
        } catch (Throwable t) {
            photoBusy = false;
            toast(c.getString(R.string.sec_bk_err_unknown));
        }
    }

    /** An engine failure as a bulletin; NEEDS_PLAN (locked) offers the code sheet instead. */
    private void toastError(Context c, SecuredError e) {
        if (destroyed || getParentActivity() == null) return;
        if (SecuredPlanGate.offerCodeFor(this, e)) return;
        toast(errorText(c, e));
    }

    private void toast(String m) {
        if (destroyed || getParentActivity() == null) return;
        Kit.showBulletin(this, BulletinFactory.of(this).createErrorBulletin(m, SecuredResourcesProvider.get()));
    }

    // ---- data and storage ------------------------------------------------------------------------------------

    private void addStorage(Context c, Theme.ResourcesProvider rp) {
        final HeaderCell h = new HeaderCell(c, rp);
        h.setText(c.getString(R.string.sec_r2s_storage_header));
        content.addView(h);

        final TextSettingsCell keep = new TextSettingsCell(c, rp);
        keep.setTextAndValue(c.getString(R.string.sec_r2s_keep_media), keepLabel(c, retention()), true);
        keep.setOnClickListener(v -> chooseRetention(c));
        content.addView(keep);

        if (msgKeepState != MSG_UNAVAILABLE) {
            final TextSettingsCell keepMsgs = new TextSettingsCell(c, rp);
            keepMsgs.setTextAndValue(c.getString(R.string.seckeep_row),
                    msgKeepState == MSG_LOADED ? keepMsgLabel(c, msgKeepDays) : "", true);
            keepMsgs.setEnabled(msgKeepState == MSG_LOADED && !msgKeepBusy);
            keepMsgs.setAlpha(msgKeepState == MSG_LOADED ? 1f : 0.6f);
            keepMsgs.setOnClickListener(v -> chooseMsgRetention(c));
            content.addView(keepMsgs);
            loadMsgRetention();
        }

        final TextSettingsCell size = new TextSettingsCell(c, rp);
        size.setTextAndValue(c.getString(R.string.sec_r2s_on_phone), storageText != null ? storageText : "", true);
        content.addView(size);

        final TextSettingsCell clear = new TextSettingsCell(c, rp);
        clear.setText(c.getString(R.string.sec_r2s_clear), false);
        clear.setTextColor(Kit.color(Theme.key_text_RedBold));
        clear.setOnClickListener(v -> confirmClear(c));
        content.addView(clear);

        final TextInfoPrivacyCell info = new TextInfoPrivacyCell(c, rp);
        info.setText(c.getString(msgKeepState != MSG_UNAVAILABLE ? R.string.seckeep_storage_info : R.string.sec_r2s_keep_info));
        content.addView(info);
        loadStorage(c);
    }

    private Integer retention() {
        try {
            return engine != null ? engine.mediaRetentionDays() : null;
        } catch (Throwable t) {
            return null;
        }
    }

    private static String keepLabel(Context c, Integer days) {
        if (days == null || days <= 0) return c.getString(R.string.sec_r2s_keep_forever);
        if (days <= 3) return c.getString(R.string.sec_r2s_keep_3d);
        if (days <= 7) return c.getString(R.string.sec_r2s_keep_1w);
        return c.getString(R.string.sec_r2s_keep_1m);
    }

    private void loadStorage(Context c) {
        if (engine == null) return;
        try {
            engine.mediaStorage(result -> ui(() -> {
                if (destroyed) return;
                final String next = result instanceof SecuredResult.Ok
                        ? AndroidUtilities.formatFileSize(((MediaStorage) ((SecuredResult.Ok<?>) result).getValue()).getBytes())
                        : c.getString(R.string.sec_r2s_unknown);
                if (next.equals(storageText)) return;
                storageText = next;
                refreshKeepingStorage();
            }));
        } catch (Throwable t) {
            storageText = c.getString(R.string.sec_r2s_unknown);
        }
    }

    /** Redraws with the loaded size without asking the engine again (refresh() would loop). */
    private void refreshKeepingStorage() {
        final String keep = storageText;
        refresh();
        storageText = keep;
    }

    private static String keepMsgLabel(Context c, Integer days) {
        if (days == null || days <= 0) return c.getString(R.string.seckeep_forever);
        if (days == 365) return c.getString(R.string.seckeep_1y);
        if (days == 30) return c.getString(R.string.seckeep_1m);
        if (days == 7) return c.getString(R.string.seckeep_1w);
        return c.getString(R.string.seckeep_days, days);
    }

    private void loadMsgRetention() {
        if (engine == null || msgKeepState != MSG_NOT_ASKED) return;
        msgKeepState = MSG_ASKING;
        try {
            engine.messageRetentionDays(result -> ui(() -> {
                if (destroyed) return;
                if (result instanceof SecuredResult.Ok) {
                    msgKeepDays = (Integer) ((SecuredResult.Ok<?>) result).getValue();
                    msgKeepState = MSG_LOADED;
                } else {
                    msgKeepState = MSG_UNAVAILABLE;   // not built yet or refused: no row, no crash
                }
                refreshKeepingStorage();
            }));
        } catch (Throwable t) {
            msgKeepState = MSG_UNAVAILABLE;
        }
    }

    private void chooseMsgRetention(Context c) {
        if (engine == null || msgKeepState != MSG_LOADED || msgKeepBusy) return;
        final CharSequence[] labels = {c.getString(R.string.seckeep_1y), c.getString(R.string.seckeep_1m),
                c.getString(R.string.seckeep_1w), c.getString(R.string.seckeep_forever)};
        final AlertDialog.Builder b = new AlertDialog.Builder(c, SecuredResourcesProvider.get());
        b.setTitle(c.getString(R.string.seckeep_row));
        b.setItems(labels, (d, which) -> {
            final Integer days = KEEP_MSG_DAYS[which] == 0 ? null : KEEP_MSG_DAYS[which];
            final boolean same = days == null ? msgKeepDays == null || msgKeepDays <= 0 : days.equals(msgKeepDays);
            if (same) return;
            final boolean shorter = days != null && (msgKeepDays == null || msgKeepDays <= 0 || days < msgKeepDays);
            if (shorter) confirmMsgRetention(c, days); else applyMsgRetention(c, days);
        });
        b.setNegativeButton(c.getString(R.string.sec_bs_cancel), null);
        Kit.show(this, b.create());
    }

    private void confirmMsgRetention(Context c, Integer days) {
        final AlertDialog.Builder b = new AlertDialog.Builder(c, SecuredResourcesProvider.get());
        b.setTitle(c.getString(R.string.seckeep_confirm_title));
        b.setMessage(c.getString(R.string.seckeep_confirm_text, keepMsgLabel(c, days)));
        b.setNegativeButton(c.getString(R.string.sec_bs_cancel), null);
        b.setPositiveButton(c.getString(R.string.seckeep_confirm_button), (d, w) -> applyMsgRetention(c, days));
        final AlertDialog dialog = b.create();
        Kit.show(this, dialog);
        dialog.redPositive();
    }

    private void applyMsgRetention(Context c, Integer days) {
        if (engine == null || msgKeepBusy) return;
        msgKeepBusy = true;
        refreshKeepingStorage();
        try {
            engine.setMessageRetentionDays(days, result -> ui(() -> {
                msgKeepBusy = false;
                if (destroyed) return;
                if (result instanceof SecuredResult.Err) {
                    toastError(c, ((SecuredResult.Err) result).getError());
                } else {
                    msgKeepDays = days;
                }
                refreshKeepingStorage();
            }));
        } catch (Throwable t) {
            msgKeepBusy = false;
            toast(c.getString(R.string.sec_bk_err_unknown));
            refreshKeepingStorage();
        }
    }

    private void chooseRetention(Context c) {
        if (engine == null) return;
        final CharSequence[] labels = {c.getString(R.string.sec_r2s_keep_3d), c.getString(R.string.sec_r2s_keep_1w),
                c.getString(R.string.sec_r2s_keep_1m), c.getString(R.string.sec_r2s_keep_forever)};
        final AlertDialog.Builder b = new AlertDialog.Builder(c, SecuredResourcesProvider.get());
        b.setTitle(c.getString(R.string.sec_r2s_keep_media));
        b.setItems(labels, (d, which) -> {
            final Integer days = KEEP_DAYS[which] == 0 ? null : KEEP_DAYS[which];
            try {
                engine.setMediaRetention(days, result -> ui(() -> {
                    if (destroyed) return;
                    if (result instanceof SecuredResult.Err) toastError(c, ((SecuredResult.Err) result).getError());
                    refresh();
                }));
            } catch (Throwable t) {
                toast(c.getString(R.string.sec_bk_err_unknown));
            }
        });
        b.setNegativeButton(c.getString(R.string.sec_bs_cancel), null);
        Kit.show(this, b.create());
    }

    private void confirmClear(Context c) {
        if (engine == null) return;
        final AlertDialog.Builder b = new AlertDialog.Builder(c, SecuredResourcesProvider.get());
        b.setTitle(c.getString(R.string.sec_r2s_clear_title));
        b.setMessage(c.getString(R.string.sec_r2s_clear_text));
        b.setNegativeButton(c.getString(R.string.sec_bs_cancel), null);
        b.setPositiveButton(c.getString(R.string.sec_r2s_clear_confirm), (d, w) -> {
            try {
                engine.clearMedia(result -> ui(() -> {
                    if (destroyed) return;
                    if (result instanceof SecuredResult.Err) {
                        toastError(c, ((SecuredResult.Err) result).getError());
                    } else {
                        storageText = null;
                    }
                    refresh();
                }));
            } catch (Throwable t) {
                toast(c.getString(R.string.sec_bk_err_unknown));
            }
        });
        final AlertDialog dialog = b.create();
        Kit.show(this, dialog);
        dialog.redPositive();
    }

    private void editName(Context c) {
        if (engine == null) return;
        final EditText input = new EditText(c);
        input.setFilters(new android.text.InputFilter[]{Kit.nameLengthFilter()});   // H8: 50 characters, capped while typing
        input.setText(currentName());
        input.setSelection(input.getText().length());
        input.setHint(R.string.sec_profile_name_hint);
        input.setHintTextColor(Kit.color(Theme.key_windowBackgroundWhiteGrayText));
        input.setTextColor(Kit.color(Theme.key_windowBackgroundWhiteBlackText));
        input.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 17);
        input.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO);
        input.setSingleLine(true);
        input.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_CAP_WORDS | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        input.setImeOptions(EditorInfo.IME_ACTION_DONE | EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING);   // keyboard doesn't learn Secured names
        input.setPadding(dp(16), dp(12), dp(16), dp(12));
        input.setBackground(Kit.roundRect(Theme.multAlpha(Kit.color(Theme.key_windowBackgroundWhiteBlackText), 0.06f), 12));
        final FrameLayout box = new FrameLayout(c);
        box.addView(input, new FrameLayout.LayoutParams(-1, -2));
        box.setPadding(dp(20), dp(4), dp(20), 0);

        final AlertDialog.Builder b = new AlertDialog.Builder(c, SecuredResourcesProvider.get());
        b.setTitle(c.getString(R.string.sec_set_name));
        b.setView(box);
        b.setNegativeButton(c.getString(R.string.sec_bs_cancel), null);
        b.setPositiveButton(c.getString(R.string.sec_set_save), (d, w) -> {
            AndroidUtilities.hideKeyboard(input);
            save(c, input.getText().toString().trim());
        });
        Kit.show(this, b.create());
        input.requestFocus();
        AndroidUtilities.showKeyboard(input);
    }

    private void save(Context c, String name) {
        if (engine == null || name.isEmpty() || name.equals(currentName())) return;
        error = null;
        try {
            engine.updateProfile(name, result -> ui(() -> {
                if (destroyed) return;
                if (result instanceof SecuredResult.Err) {
                    final SecuredError e = ((SecuredResult.Err) result).getError();
                    final String m = e.getMessage();
                    error = m == null || m.isEmpty() ? c.getString(R.string.sec_bk_err_unknown) : m;
                }
                refresh();
            }));
        } catch (Throwable t) {
            error = c.getString(R.string.sec_bk_err_unknown);
            refresh();
        }
    }
}
