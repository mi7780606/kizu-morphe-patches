# Twitch Android 31.3.1 Verified Player Options Menu Reference

Verified directly from the supplied Twitch Android `31.3.1` (build code `3103016`) `base.apk` (`resources.arsc`, AXML layouts, and `classes.dex`–`classes6.dex`).

## Summary

`@string/options_title` (`0x7f150f9a`) is referenced in **exactly two places** across the entire APK:

1. **Classic Theatre XML Options Menu** (`Lgt10;` + `Las10;`, layout `res/layout/stream_settings_fragment.xml` `0x7f0e0471`)
2. **Vertical / Skyline Theatre Compose Options ModalBottomSheet** (`Lpp60;`, hosted by `Lep70;` for live streams and `Lrnn;` for VODs)

## Path 1: Classic Theatre XML (`Lgt10;` / `Las10;`)

- **Layout**: `res/layout/stream_settings_fragment.xml` (`0x7f0e0471`)
  - Inflated by `Lv3k;->r(Landroidx/fragment/app/n;)Lgt10;` (called by `Lht10;->a()`)
  - Root container: `<LinearLayout android:id="@id/stream_settings_container">` (`0x7f0b13df`), stored in `BaseViewDelegate.b:Landroid/view/View;`
  - Main scroll container: `<androidx.core.widget.NestedScrollView android:id="@id/options_scrollview">` (`0x7f0b0e40`, `Lgt10.A`)
  - Main column: `options_scrollview.getChildAt(0)` (vertical `LinearLayout`), starting with `<TextView android:id="@id/profile_header" android:text="@string/options_title"/>`
  - Quality list: `<LinearLayout android:id="@id/quality_options">` (`0x7f0b10a2`, `Lgt10.q`)
- **Critical crash lesson (`Lgt10;->E()V`)**:
  - `Lgt10;->E()` iterates `0 until q.childCount` on `Lgt10.q` (`@id/quality_options`) and executes `check-cast v3, Ltv/twitch/android/shared/ui/elements/bottomsheet/LabeledCheckBox;`.
  - **Never** add custom views into `@id/quality_options`; always insert into the outer vertical `LinearLayout` (`options_scrollview.getChildAt(0)`), which `Lgt10` never iterates.
- **Verified Hook**:
  - `classes.dex`: `Las10;->v2(Ltv/twitch/android/core/mvp/viewdelegate/BaseViewDelegate;)V` (`.registers 10`, `p0=v8`, `p1=v9`)
  - Immediately after `0x000c: iput-object v9, v8, Las10;->M:Lgt10;`, `v2` and `v3` are dead.
  - Passes `Lgt10.b` (`BaseViewDelegate.b:Landroid/view/View;`) and `Las10.D` (`Lht10;`, extends `ViewDelegateFactory`) to `PlayerOptionsMenuSupport.onStreamSettingsAttached(View, Object)`.
  - Sheet dismissal calls `ViewDelegateFactory.b()` (`DetachViewRequested`), matching `Lgr10;->invoke`.

## Path 2: Vertical / Skyline Theatre Compose (`Lpp60;` / `Lep70;` / `Lrnn;`)

- **Header Composable**: `classes5.dex`: `Lpp60;->j(Lux9;I)V` (`.registers 12`, `ins=2`, `outs=10`)
  - References `0x7f150f9a` (`@string/options_title`) and emits the title via `0x002f: invoke-static/range {v0..v9}, Lr2s;->e(...)` (`v7` = `Lux9` Composer).
  - Called inside `Lpp60;->n(...)`'s vertical `Column` at `0x441`.
- **Native Compose UI primitives (verified in `Lpp60;->b`)**:
  - Section header: `Lv3k;->c(IILux9;Lleq;Ljava/lang/String;)V` (`changed=0, defaultMask=1, composer=v7, modifier=null, title`)
  - ActionSheet row: `Ls4k;->b(Ljava/lang/String;Lleq;Ljava/lang/String;ZLsii;Lkotlin/jvm/functions/Function2;Lkotlin/jvm/functions/Function2;Lux9;II)V` (`changed=0, defaultMask=0x6e (110)`, `onClick: Lsii` (`Function0<Unit>`), `Unit = Ltl50;->a`)
- **Dismiss Callbacks**:
  - Live streams: `classes.dex`: `Lep70;->invoke(Object, Object)Object` (`0x0035: check-cast v4, Lsii;`)
  - VODs: `classes5.dex`: `Lrnn;->invoke(Object, Object)Object` (`0x0046: check-cast v6, Lsii;`)
  - Both are the `ModalBottomSheet` `onDismissRequest` lambdas (`Lwlc` / `Lkr70`) that set `MutableState<Boolean>` to `false`.
