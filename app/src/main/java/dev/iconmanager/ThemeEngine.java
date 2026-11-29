package dev.iconmanager;

import android.content.ContentResolver;
import android.content.Context;
import android.database.Cursor;
import android.util.Log;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.net.Uri;
import android.provider.DocumentsContract;
import android.util.Xml;
import org.xmlpull.v1.XmlPullParser;
import org.xmlpull.v1.XmlSerializer;
import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.StringWriter;
import java.security.MessageDigest;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.HashSet;
import java.util.zip.CRC32;
import java.util.zip.DeflaterOutputStream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;

final class ThemeEngine {
    record Format(String name, int layerSize, int iconSize, int contentSize) {}
    record Result(Uri uri, int apps, String filename, boolean clearFolderBackground, long bytes) {
        Result(Uri uri, int apps, String filename, boolean clearFolderBackground) {
            this(uri, apps, filename, clearFolderBackground, 0);
        }
    }
    record Built(File file, int apps) {}
    interface Progress { void update(int done, int total); }
    private static final long MAX_TEMPLATE = 256L * 1024 * 1024;
    private static final long MAX_ICONS = 128L * 1024 * 1024;
    // Built-in, device-verified HnTheme profile; exports never depend on a user-supplied sample.
    static final String LAUNCHER = "com.hihonor.android.launcher";
    private static final String FOLDER_COLORS = "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n"
            + "<resources><color name=\"magic_gray_4\">#00000000</color></resources>\n";
    private static final String FOLDER_GLASS = "<?xml version=\"1.0\" encoding=\"UTF-8\"?>"
            + "<HnTheme><transparent>false</transparent><highlight>true</highlight></HnTheme>";
    private static final String STATUSBAR_MODULE = "com.android.systemui.status";
    private static final String VOLTE_RESOURCE_DIRECTORY = "res/drawable-xxhdpi/";
    private static final List<String> VOLTE_ICON_NAMES = List.of(
            "ic_statusbar_volte",
            "ic_statusbar_volte_dl",
            "ic_statusbar_volte_dl_center",
            "ic_statusbar_volte_sig_dl",
            "ic_statusbar_incall_double_volte",
            "ic_statusbar_superscript_double_icon1",
            "ic_statusbar_superscript_double_icon2",
            "ic_statusbar_superscript_icon1",
            "ic_statusbar_superscript_icon2",
            "ic_statusbar_superscript_icon_double");
    private static final int VOLTE_ICON_WIDTH = 1;
    private static final int VOLTE_ICON_HEIGHT = 60;

    static Format inspect(Context context, Uri uri) throws Exception {
        File theme = File.createTempFile("sample-", ".hnt", context.getCacheDir());
        File icons = File.createTempFile("sample-icons-", ".zip", context.getCacheDir());
        try {
            try (InputStream input = require(context.getContentResolver().openInputStream(uri));
                 OutputStream output = new FileOutputStream(theme)) {
                copyLimited(input, output, MAX_TEMPLATE);
            }
            try (ZipFile zip = new ZipFile(theme)) {
                ZipEntry description = zip.getEntry("description.xml");
                ZipEntry inner = zip.getEntry("icons");
                if (description == null || inner == null) throw invalidTemplate(context);
                try (InputStream input = zip.getInputStream(description)) {
                    ByteArrayOutputStream bytes = new ByteArrayOutputStream();
                    copyLimited(input, bytes, 1024 * 1024);
                    XmlPullParser parser = Xml.newPullParser();
                    parser.setInput(new java.io.ByteArrayInputStream(bytes.toByteArray()), "UTF-8");
                    boolean root = false;
                    for (int event = parser.nextToken(); event != XmlPullParser.END_DOCUMENT;
                         event = parser.nextToken()) {
                        if (event == XmlPullParser.DOCDECL) throw invalidTemplate(context);
                        if (event == XmlPullParser.START_TAG && !root) {
                            if (!"HnTheme".equals(parser.getName()) && !"HwTheme".equals(parser.getName())) {
                                throw invalidTemplate(context);
                            }
                            root = true;
                        }
                    }
                    if (!root) throw invalidTemplate(context);
                }
                try (InputStream input = zip.getInputStream(inner);
                     OutputStream output = new FileOutputStream(icons)) {
                    copyLimited(input, output, MAX_ICONS);
                }
            }
            int layerSize = 0;
            int iconSize;
            int contentSize;
            try (ZipFile zip = new ZipFile(icons)) {
                var entries = zip.entries();
                while (entries.hasMoreElements()) {
                    ZipEntry entry = entries.nextElement();
                    if (!entry.getName().contains("/") && entry.getName().endsWith(".png")
                            && IconRepository.safeName(entry.getName().substring(0, entry.getName().length() - 4))
                            && !entry.getName().startsWith("icon_")) {
                        int size = imageSize(zip, entry);
                        return new Format(documentName(context.getContentResolver(), uri), size, size, size);
                    }
                    if (entry.getName().endsWith("/foreground.png")
                            && zip.getEntry(entry.getName().replace("/foreground.png", "/background.png")) != null) {
                        layerSize = imageSize(zip, entry);
                        int backgroundSize = imageSize(zip,
                                zip.getEntry(entry.getName().replace("/foreground.png", "/background.png")));
                        if (backgroundSize != layerSize) throw invalidTemplate(context);
                        break;
                    }
                }
                ZipEntry mask = zip.getEntry("icon_mask.png");
                if (layerSize == 0 || mask == null) throw invalidTemplate(context);
                iconSize = imageSize(zip, mask);
                Bitmap bitmap;
                try (InputStream input = zip.getInputStream(mask)) {
                    ByteArrayOutputStream bytes = new ByteArrayOutputStream();
                    copyLimited(input, bytes, 4L * 1024 * 1024);
                    bitmap = BitmapFactory.decodeByteArray(bytes.toByteArray(), 0, bytes.size());
                }
                if (bitmap == null) throw invalidTemplate(context);
                int left = iconSize, top = iconSize, right = -1, bottom = -1;
                for (int y = 0; y < iconSize; y++) {
                    for (int x = 0; x < iconSize; x++) {
                        if (Color.alpha(bitmap.getPixel(x, y)) > 0) {
                            left = Math.min(left, x); right = Math.max(right, x);
                            top = Math.min(top, y); bottom = Math.max(bottom, y);
                        }
                    }
                }
                bitmap.recycle();
                contentSize = Math.max(right - left + 1, bottom - top + 1);
                if (contentSize < 32 || contentSize > iconSize || iconSize > layerSize) {
                    throw invalidTemplate(context);
                }
            }
            return new Format(documentName(context.getContentResolver(), uri), layerSize, iconSize, contentSize);
        } finally {
            removeTemp(theme);
            removeTemp(icons);
        }
    }

    private static int imageSize(ZipFile zip, ZipEntry entry) throws IOException {
        BitmapFactory.Options options = new BitmapFactory.Options();
        options.inJustDecodeBounds = true;
        try (InputStream input = zip.getInputStream(entry)) {
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            copyLimited(input, bytes, 4L * 1024 * 1024);
            BitmapFactory.decodeByteArray(bytes.toByteArray(), 0, bytes.size(), options);
        }
        if (options.outWidth < 32 || options.outWidth > 1024 || options.outWidth != options.outHeight) {
            throw new IOException(App.text(R.string.sample_size_error));
        }
        return options.outWidth;
    }

    static String filename(String raw) {
        return filename(raw, ".hnt");
    }

    static boolean validExtension(String extension) {
        return ".hnt".equals(extension) || ".hwt".equals(extension);
    }

    private static boolean themeFilename(String name) {
        String lower = name.toLowerCase(Locale.ROOT);
        return lower.endsWith(".hnt") || lower.endsWith(".hwt");
    }

    static String filename(String raw, String extension) {
        if (!validExtension(extension)) throw new IllegalArgumentException(App.text(R.string.export_extension_invalid));
        String value = raw.trim();
        if (value.isEmpty() || value.length() > 100 || value.matches(".*[\\\\/:*?\"<>|\\p{Cntrl}].*")
                || value.startsWith(".") || value.endsWith(".") || value.endsWith(" ")) {
            throw new IllegalArgumentException("filename");
        }
        if (themeFilename(value)) value = value.substring(0, value.length() - 4);
        value += extension;
        return value;
    }

    static String datedFilename(String title, LocalDateTime createdAt) {
        return datedFilename(title, createdAt, 1);
    }

    static String datedFilename(String title, LocalDateTime createdAt, int copy) {
        return datedFilename(title, createdAt, copy, ".hnt");
    }

    static String datedFilename(String title, LocalDateTime createdAt, int copy, String extension) {
        if (!validExtension(extension)) throw new IllegalArgumentException(App.text(R.string.export_extension_invalid));
        if (copy < 1) throw new IllegalArgumentException("copy");
        String base = title.strip().replaceAll("[\\\\/:*?\"<>|\\p{Cntrl}]", "_").replaceAll("\\s+", " ");
        if (base.isBlank()) throw new IllegalArgumentException(App.text(R.string.title_required));
        base = base.replaceAll("^\\.+|[. ]+$", "_");
        String suffix = "_" + createdAt.format(DateTimeFormatter.ofPattern("uuuu-MM-dd_HH-mm-ss", Locale.ROOT))
                + (copy > 1 ? "_" + copy : "") + extension;
        int limit = 100 - suffix.length();
        if (base.length() > limit) {
            int end = Character.isHighSurrogate(base.charAt(limit - 1)) ? limit - 1 : limit;
            base = base.substring(0, end);
        }
        return filename(base + suffix, extension);
    }

    static void validateTree(Context context, Uri tree) throws IOException {
        if (!"content".equals(tree.getScheme())
                || !"com.android.externalstorage.documents".equals(tree.getAuthority())
                || !DocumentsContract.isTreeUri(tree)
                || !"primary:Honor/Themes".equalsIgnoreCase(DocumentsContract.getTreeDocumentId(tree))) {
            throw new IOException(context.getString(R.string.destination_error));
        }
        Uri doc = DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree));
        try (Cursor cursor = context.getContentResolver().query(doc,
                new String[]{DocumentsContract.Document.COLUMN_MIME_TYPE, DocumentsContract.Document.COLUMN_FLAGS},
                null, null, null)) {
            if (cursor == null || !cursor.moveToFirst()
                    || !DocumentsContract.Document.MIME_TYPE_DIR.equals(cursor.getString(0))
                    || (cursor.getLong(1) & DocumentsContract.Document.FLAG_DIR_SUPPORTS_CREATE) == 0) {
                throw new IOException(context.getString(R.string.access_lost));
            }
        }
    }

    static String availableDatedFilename(ContentResolver resolver, Uri tree, String title, LocalDateTime createdAt)
            throws IOException {
        return availableDatedFilename(resolver, tree, title, createdAt, ".hnt");
    }

    static String availableDatedFilename(ContentResolver resolver, Uri tree, String title, LocalDateTime createdAt,
                                         String extension) throws IOException {
        for (int copy = 1; copy <= 99; copy++) {
            String name = datedFilename(title, createdAt, copy, extension);
            if (!exists(resolver, tree, name)) return name;
        }
        throw new IOException(App.text(R.string.filename_unavailable));
    }

    static String availableThemeTitle(ContentResolver resolver, Uri tree, String title) throws IOException {
        return nextThemeTitle(existingFoundryTitles(resolver, tree), title);
    }

    static String nextThemeTitle(Set<String> existing, String title) throws IOException {
        int latest = existing.contains(title.toLowerCase(Locale.ROOT)) ? 1 : 0;
        java.util.regex.Pattern versioned = java.util.regex.Pattern.compile(".* v(\\d{1,4})");
        for (String name : existing) {
            java.util.regex.Matcher matcher = versioned.matcher(name);
            if (!matcher.matches()) continue;
            int version = Integer.parseInt(matcher.group(1));
            if (version > latest && version >= 2
                    && versionedTitle(title, version).toLowerCase(Locale.ROOT).equals(name)) latest = version;
        }
        if (latest == 0) return title;
        if (latest >= 9999) throw new IOException(App.text(R.string.title_unavailable));
        return versionedTitle(title, latest + 1);
    }

    static String versionedTitle(String title, int version) {
        if (version < 2) throw new IllegalArgumentException("version");
        String suffix = " v" + version;
        int limit = 100 - suffix.length();
        int end = Math.min(title.length(), limit);
        if (end > 0 && end < title.length() && Character.isHighSurrogate(title.charAt(end - 1))) end--;
        return title.substring(0, end) + suffix;
    }

    private static Set<String> existingFoundryTitles(ContentResolver resolver, Uri tree) throws IOException {
        Set<String> titles = new HashSet<>();
        Uri children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree));
        try (Cursor cursor = resolver.query(children,
                new String[]{DocumentsContract.Document.COLUMN_DISPLAY_NAME, DocumentsContract.Document.COLUMN_DOCUMENT_ID},
                null, null, null)) {
            if (cursor == null) throw new IOException(App.text(R.string.folder_read_error));
            while (cursor.moveToNext()) {
                String name = cursor.getString(0);
                if (name == null || !themeFilename(name)) continue;
                Uri document = DocumentsContract.buildDocumentUriUsingTree(tree, cursor.getString(1));
                try {
                    String[] metadata = readThemeIdentity(resolver, document);
                    if (metadata != null && "Icon Foundry by ToLive".equalsIgnoreCase(metadata[1])) {
                        titles.add(metadata[0].toLowerCase(Locale.ROOT));
                    }
                } catch (IOException error) {
                    android.util.Log.w("IconManager", "Не удалось прочитать метаданные темы " + name, error);
                }
            }
        }
        return titles;
    }

    private static String[] readThemeIdentity(ContentResolver resolver, Uri document) throws IOException {
        try (InputStream input = require(resolver.openInputStream(document));
             ZipInputStream zip = new ZipInputStream(input)) {
            for (ZipEntry entry; (entry = zip.getNextEntry()) != null;) {
                if (!"description.xml".equals(entry.getName())) {
                    zip.closeEntry();
                    continue;
                }
                ByteArrayOutputStream bytes = new ByteArrayOutputStream();
                copyLimited(zip, bytes, 1024 * 1024);
                XmlPullParser parser = Xml.newPullParser();
                parser.setFeature(XmlPullParser.FEATURE_PROCESS_DOCDECL, false);
                parser.setInput(new java.io.ByteArrayInputStream(bytes.toByteArray()), "UTF-8");
                String title = null;
                String designer = null;
                boolean root = false;
                for (int event = parser.nextToken(); event != XmlPullParser.END_DOCUMENT;
                     event = parser.nextToken()) {
                    if (event == XmlPullParser.DOCDECL) throw new IOException(App.text(R.string.theme_xml_invalid));
                    if (event == XmlPullParser.START_TAG) {
                        String tag = parser.getName();
                        if (!root) {
                            if (!"HnTheme".equals(tag)) throw new IOException(App.text(R.string.theme_metadata_format));
                            root = true;
                        }
                        if ("title".equals(tag)) title = parser.nextText().trim();
                        else if ("designer".equals(tag)) designer = parser.nextText().trim();
                    }
                }
                if (!root || title == null || title.isEmpty() || designer == null) return null;
                return new String[]{title, designer};
            }
        } catch (Exception error) {
            if (error instanceof IOException io) throw io;
            throw new IOException(App.text(R.string.theme_metadata_error), error);
        }
        return null;
    }

    static boolean exists(ContentResolver resolver, Uri tree, String filename) throws IOException {
        return findDocument(resolver, tree, filename) != null;
    }

    static Uri findDocument(ContentResolver resolver, Uri tree, String filename) throws IOException {
        Uri children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree));
        try (Cursor cursor = resolver.query(children,
                new String[]{DocumentsContract.Document.COLUMN_DISPLAY_NAME, DocumentsContract.Document.COLUMN_DOCUMENT_ID},
                null, null, null)) {
            if (cursor == null) throw new IOException(App.text(R.string.folder_read_error));
            while (cursor.moveToNext()) {
                if (filename.equalsIgnoreCase(cursor.getString(0))) {
                    return DocumentsContract.buildDocumentUriUsingTree(tree, cursor.getString(1));
                }
            }
        }
        return null;
    }

    /**
     * HONOR looks up {@code <activity class>.png} before {@code <package>.png}, and the activity
     * file is global: it themes every installed app whose launcher activity has that class name.
     */
    static Map<String, String> targets(List<IconRepository.App> apps, IconRepository.Pack pack,
                                       Map<String, String> overrides) throws IOException {
        return targets(apps, new SelectedIcons(pack, overrides));
    }

    private static Map<String, String> targets(List<IconRepository.App> apps, SelectedIcons selectedIcons)
            throws IOException {
        Map<String, List<IconRepository.App>> groups = new LinkedHashMap<>();
        Map<String, List<IconRepository.App>> classOwners = new LinkedHashMap<>();
        for (IconRepository.App app : apps) {
            groups.computeIfAbsent(app.component().getPackageName(), key -> new ArrayList<>()).add(app);
            classOwners.computeIfAbsent(app.component().getClassName(), key -> new ArrayList<>()).add(app);
        }
        Map<String, String> targets = new LinkedHashMap<>();
        for (var group : groups.entrySet()) {
            String common = selectedIcons.get(group.getValue().get(0));
            boolean same = true, allThemed = true;
            for (IconRepository.App app : group.getValue()) {
                String selected = selectedIcons.get(app);
                if (!java.util.Objects.equals(common, selected)) same = false;
                if (selected == null) allThemed = false;
            }
            // Prefer package keys: unrelated apps can share an activity class (e.g. Calendar).
            if (same) {
                if (common != null) addTarget(targets, group.getKey(), common);
                continue;
            }
            String base = null;
            if (allThemed) {
                base = common;
                for (IconRepository.App app : group.getValue()) {
                    if (sharedClassConflict(app, classOwners, selectedIcons)) base = selectedIcons.get(app);
                }
                for (IconRepository.App app : group.getValue()) {
                    if (IconRepository.Pack.isLegacyContacts(app.component())
                            && app.component().getClassName().endsWith(".PeopleActivity")) {
                        base = selectedIcons.get(app);
                    }
                }
                addTarget(targets, group.getKey(), base);
            }
            for (IconRepository.App app : group.getValue()) {
                String selected = selectedIcons.get(app);
                if (selected == null || selected.equals(base)) continue;
                String activity = app.component().getClassName();
                if (sharedClassConflict(app, classOwners, selectedIcons)) {
                    // Writing the class file would also replace other apps' icons; keep the package icon.
                    Log.w("IconManager", "Skipping shared activity icon " + app.key());
                    continue;
                }
                addTarget(targets, activity, selected);
            }
        }
        return targets;
    }

    private static boolean sharedClassConflict(IconRepository.App app, Map<String, List<IconRepository.App>> classOwners,
                                               SelectedIcons selectedIcons) {
        String selected = selectedIcons.get(app);
        for (IconRepository.App owner : classOwners.get(app.component().getClassName())) {
            if (!java.util.Objects.equals(selected, selectedIcons.get(owner))) return true;
        }
        return false;
    }

    static Map<String, String> exportTargets(List<IconRepository.App> apps, IconRepository.Pack pack,
                                              Map<String, String> overrides, boolean fullPack) throws IOException {
        apps = exportApps(apps, overrides, fullPack);
        return exportTargets(apps, pack, new SelectedIcons(pack, overrides), fullPack);
    }

    private static Map<String, String> exportTargets(List<IconRepository.App> apps, IconRepository.Pack pack,
                                                     SelectedIcons selectedIcons, boolean fullPack) throws IOException {
        Map<String, String> result = new LinkedHashMap<>();
        if (fullPack) {
            // Future installations resolve through their package key, not another app's activity name.
            result.putAll(pack.byPackage);
            for (IconRepository.App app : apps) result.remove(app.component().getPackageName());
        }
        Map<String, String> installed = targets(apps, selectedIcons);
        for (var entry : installed.entrySet()) addTarget(result, entry.getKey(), entry.getValue());
        return result;
    }

    static int exportCount(List<IconRepository.App> apps, IconRepository.Pack pack,
                           Map<String, String> overrides, boolean fullPack) {
        apps = exportApps(apps, overrides, fullPack);
        return exportCount(apps, pack, new SelectedIcons(pack, overrides), fullPack);
    }

    private static int exportCount(List<IconRepository.App> apps, IconRepository.Pack pack,
                                   SelectedIcons selectedIcons, boolean fullPack) {
        int count = 0;
        java.util.Set<String> installed = new java.util.HashSet<>();
        for (IconRepository.App app : apps) {
            installed.add(app.component().getPackageName());
            if (selectedIcons.get(app) != null) count++;
        }
        if (fullPack) for (String packageName : pack.byPackage.keySet()) if (!installed.contains(packageName)) count++;
        return count;
    }

    record ExportPlan(Map<String, String> targets, int count) {}

    static ExportPlan exportPlan(List<IconRepository.App> apps, IconRepository.Pack pack,
                                 Map<String, String> overrides, boolean fullPack) throws IOException {
        List<IconRepository.App> exported = exportApps(apps, overrides, fullPack);
        SelectedIcons selectedIcons = new SelectedIcons(pack, overrides);
        return new ExportPlan(exportTargets(exported, pack, selectedIcons, fullPack),
                exportCount(exported, pack, selectedIcons, fullPack));
    }

    private static final class SelectedIcons {
        private final IconRepository.Pack pack;
        private final Map<String, String> overrides;
        private final Map<String, String> selected = new java.util.HashMap<>();

        SelectedIcons(IconRepository.Pack pack, Map<String, String> overrides) {
            this.pack = pack;
            this.overrides = overrides;
        }

        String get(IconRepository.App app) {
            String key = app.key();
            if (selected.containsKey(key)) return selected.get(key);
            String value = pack.selected(app, overrides);
            selected.put(key, value);
            return value;
        }
    }

    private static List<IconRepository.App> exportApps(List<IconRepository.App> apps,
                                                       Map<String, String> overrides, boolean fullPack) {
        if (!fullPack) return apps;
        List<IconRepository.App> result = new ArrayList<>(apps);
        java.util.Set<String> known = new java.util.HashSet<>();
        for (IconRepository.App app : apps) known.add(app.key());
        for (String key : overrides.keySet()) {
            if (known.contains(key)) continue;
            var component = IconRepository.component(key);
            if (component == null) throw new IllegalArgumentException(App.text(R.string.saved_app_error) + key);
            result.add(new IconRepository.App(component, component.getPackageName()));
        }
        return result;
    }

    /** Marks generated system-icon targets; never a valid pack or file reference. */
    static final String SYSTEM_ICON = "system-icon:";

    /** Gives every installed app without a pack or manual icon a filtered system icon when filters change it. */
    static Map<String, String> withFilteredSystemIcons(List<IconRepository.App> apps, IconRepository.Pack pack,
                                                       Map<String, String> overrides, List<IconFilters.Filter> filters) {
        if (!IconFilters.active(filters)) return overrides;
        Map<String, String> result = new LinkedHashMap<>(overrides);
        for (IconRepository.App app : apps) {
            if (pack.selected(app, overrides) == null) result.put(app.key(), SYSTEM_ICON + app.key());
        }
        return result;
    }

    /** Renders an app's own icon with the filters and fallback shape, matching the editor preview. */
    static Bitmap systemIcon(Context context, String key, IconShape shape, int[] corners, Bitmap shapeMask,
                             int maskSize, int size, List<IconFilters.Filter> filters) throws IOException {
        var component = IconRepository.component(key);
        if (component == null) throw new IOException(App.text(R.string.saved_app_error) + key);
        android.graphics.drawable.Drawable icon;
        try { icon = IconRepository.unthemedIcon(context.getPackageManager(), component); }
        catch (android.content.pm.PackageManager.NameNotFoundException error) {
            throw new IOException(App.text(R.string.saved_app_error) + key, error);
        }
        Bitmap source = IconShape.previewSource(icon, shape != IconShape.NONE, size);
        try {
            return shape.preview(source, maskSize, corners, shapeMask, size, filters);
        } finally { source.recycle(); }
    }

    private static void addTarget(Map<String, String> targets, String name, String icon) throws IOException {
        String old = targets.putIfAbsent(name, icon);
        if (old != null && !old.equals(icon)) {
            throw new IOException(App.text(R.string.component_conflict) + name);
        }
    }

    static Built build(Context context, String title, boolean fullPack, IconShape shape, boolean clearFolderBackground,
                       IconRepository.Pack pack,
                       List<IconRepository.App> apps, Map<String, String> overrides,
                       Bitmap cover, Progress progress) throws Exception {
        return build(context, title, fullPack, shape, clearFolderBackground, pack, apps, overrides, cover, false, progress);
    }

    static Built build(Context context, String title, boolean fullPack, IconShape shape, boolean clearFolderBackground,
                       IconRepository.Pack pack, List<IconRepository.App> apps, Map<String, String> overrides,
                       Bitmap cover, boolean hideVolte, Progress progress) throws Exception {
        return build(context, title, fullPack, shape, null, clearFolderBackground, pack, apps, overrides,
                cover, null, null, false, false, null, false, true, null, 100, List.of(), null, hideVolte, progress);
    }

    static Built build(Context context, String title, boolean fullPack, IconShape shape, boolean clearFolderBackground,
                       IconRepository.Pack pack, List<IconRepository.App> apps, Map<String, String> overrides,
                       Bitmap cover, File wallpaper, Progress progress) throws Exception {
        return build(context, title, fullPack, shape, clearFolderBackground, pack, apps, overrides,
                cover, wallpaper, null, false, progress);
    }

    static Built build(Context context, String title, boolean fullPack, IconShape shape, boolean clearFolderBackground,
                       IconRepository.Pack pack, List<IconRepository.App> apps, Map<String, String> overrides,
                       Bitmap cover, File wallpaper, Bitmap overlay, boolean overlayAll, Progress progress) throws Exception {
        return build(context, title, fullPack, shape, null, clearFolderBackground, pack, apps, overrides,
                cover, wallpaper, overlay, overlayAll, false, progress);
    }

    static Built build(Context context, String title, boolean fullPack, IconShape shape, int[] corners,
                       boolean clearFolderBackground, IconRepository.Pack pack, List<IconRepository.App> apps,
                       Map<String, String> overrides, Bitmap cover, File wallpaper, Bitmap overlay, boolean overlayAll,
                       boolean overlayClip, Progress progress) throws Exception {
        return build(context, title, fullPack, shape, corners, clearFolderBackground, pack, apps, overrides,
                cover, wallpaper, overlay, overlayAll, overlayClip, null, false, true, progress);
    }

    static Built build(Context context, String title, boolean fullPack, IconShape shape, int[] corners,
                       boolean clearFolderBackground, IconRepository.Pack pack, List<IconRepository.App> apps,
                       Map<String, String> overrides, Bitmap cover, File wallpaper, Bitmap overlay, boolean overlayAll,
                       boolean overlayClip, Bitmap background, boolean backgroundAll, boolean backgroundClip,
                       Progress progress) throws Exception {
        return build(context, title, fullPack, shape, corners, clearFolderBackground, pack, apps, overrides,
                cover, wallpaper, overlay, overlayAll, overlayClip, background, backgroundAll, backgroundClip,
                null, progress);
    }

    static Built build(Context context, String title, boolean fullPack, IconShape shape, int[] corners,
                       boolean clearFolderBackground, IconRepository.Pack pack, List<IconRepository.App> apps,
                       Map<String, String> overrides, Bitmap cover, File wallpaper, Bitmap overlay, boolean overlayAll,
                       boolean overlayClip, Bitmap background, boolean backgroundAll, boolean backgroundClip,
                       Bitmap shapeMask, Progress progress) throws Exception {
        return build(context, title, fullPack, shape, corners, clearFolderBackground, pack, apps, overrides,
                cover, wallpaper, overlay, overlayAll, overlayClip, background, backgroundAll, backgroundClip,
                shapeMask, 100, progress);
    }

    static Built build(Context context, String title, boolean fullPack, IconShape shape, int[] corners,
                       boolean clearFolderBackground, IconRepository.Pack pack, List<IconRepository.App> apps,
                       Map<String, String> overrides, Bitmap cover, File wallpaper, Bitmap overlay, boolean overlayAll,
                       boolean overlayClip, Bitmap background, boolean backgroundAll, boolean backgroundClip,
                       Bitmap shapeMask, int iconScale, Progress progress) throws Exception {
        return build(context, title, fullPack, shape, corners, clearFolderBackground, pack, apps, overrides,
                cover, wallpaper, overlay, overlayAll, overlayClip, background, backgroundAll, backgroundClip,
                shapeMask, iconScale, List.of(), progress);
    }

    static Built build(Context context, String title, boolean fullPack, IconShape shape, int[] corners,
                       boolean clearFolderBackground, IconRepository.Pack pack, List<IconRepository.App> apps,
                       Map<String, String> overrides, Bitmap cover, File wallpaper, Bitmap overlay, boolean overlayAll,
                       boolean overlayClip, Bitmap background, boolean backgroundAll, boolean backgroundClip,
                       Bitmap shapeMask, int iconScale, List<IconFilters.Filter> filters,
                       Progress progress) throws Exception {
        return build(context, title, fullPack, shape, corners, clearFolderBackground, pack, apps, overrides,
                cover, wallpaper, overlay, overlayAll, overlayClip, background, backgroundAll, backgroundClip,
                shapeMask, iconScale, filters, null, progress);
    }

    static Built build(Context context, String title, boolean fullPack, IconShape shape, int[] corners,
                       boolean clearFolderBackground, IconRepository.Pack pack, List<IconRepository.App> apps,
                       Map<String, String> overrides, Bitmap cover, File wallpaper, Bitmap overlay, boolean overlayAll,
                       boolean overlayClip, Bitmap background, boolean backgroundAll, boolean backgroundClip,
                       Bitmap shapeMask, int iconScale, List<IconFilters.Filter> filters,
                       Map<String, Integer> exportSizes, Progress progress) throws Exception {
        return build(context, title, fullPack, shape, corners, clearFolderBackground, pack, apps, overrides,
                cover, wallpaper, overlay, overlayAll, overlayClip, background, backgroundAll, backgroundClip,
                shapeMask, iconScale, filters, exportSizes, false, progress);
    }

    static Built build(Context context, String title, boolean fullPack, IconShape shape, int[] corners,
                       boolean clearFolderBackground, IconRepository.Pack pack, List<IconRepository.App> apps,
                       Map<String, String> overrides, Bitmap cover, File wallpaper, Bitmap overlay, boolean overlayAll,
                       boolean overlayClip, Bitmap background, boolean backgroundAll, boolean backgroundClip,
                       Bitmap shapeMask, int iconScale, List<IconFilters.Filter> filters,
                       Map<String, Integer> exportSizes, boolean hideVolte, Progress progress) throws Exception {
        if (iconScale < IconOverlay.MIN_SCALE || iconScale > IconOverlay.MAX_SCALE) {
            throw new IOException(App.text(R.string.icon_scale_invalid));
        }
        ExportSizes sizes = exportSizes == null ? null : new ExportSizes(pack, exportSizes);
        int size = sizes == null ? pack.iconSize() : sizes.maximum;
        Bitmap sizedOverlay = null, sizedBackground = null, sizedMask = null;
        try {
            if (overlay != null) {
                IconOverlay.validateRendered(overlay);
                sizedOverlay = overlay.getWidth() == size ? overlay : FileIcons.fit(overlay, size);
            }
            if (background != null) {
                IconBackground.validate(background);
                sizedBackground = background.getWidth() == size ? background : FileIcons.fit(background, size);
            }
            if (shapeMask != null) {
                IconMask.validate(shapeMask);
                sizedMask = shapeMask.getWidth() == size ? shapeMask : FileIcons.fit(shapeMask, size);
            }
            return buildSized(context, title, fullPack, shape, corners, clearFolderBackground, pack, apps, overrides,
                    cover, wallpaper, sizedOverlay, overlayClip, sizedBackground,
                    backgroundClip, sizedMask, size, iconScale, filters, sizes, hideVolte, progress);
        } finally {
            if (sizedOverlay != null && sizedOverlay != overlay) sizedOverlay.recycle();
            if (sizedBackground != null && sizedBackground != background) sizedBackground.recycle();
            if (sizedMask != null && sizedMask != shapeMask) sizedMask.recycle();
        }
    }

    private static Built buildSized(Context context, String title, boolean fullPack, IconShape shape, int[] corners,
                       boolean clearFolderBackground, IconRepository.Pack pack, List<IconRepository.App> apps,
                       Map<String, String> overrides, Bitmap cover, File wallpaper, Bitmap overlay,
                       boolean overlayClip, Bitmap background, boolean backgroundClip,
                       Bitmap shapeMask, int iconSize, int iconScale, List<IconFilters.Filter> filters,
                       ExportSizes sizes, boolean hideVolte, Progress progress) throws Exception {
        if (shape == IconShape.FILE && shapeMask == null) throw new IOException(App.text(R.string.mask_file_missing));
        if (overlay != null) IconOverlay.validateRendered(overlay);
        if (background != null) IconBackground.validate(background);
        overrides = withFilteredSystemIcons(apps, pack, overrides, filters);
        ExportPlan plan = exportPlan(apps, pack, overrides, fullPack);
        Map<String, String> targets = plan.targets();
        int count = plan.count();
        if (count == 0) throw new IOException(context.getString(R.string.empty_export));
        int maskSize = shape == IconShape.NONE ? IconShape.SIZE - 2 * IconShape.INSET : pack.fallbackSize();
        Bitmap border = overlay == null ? null : IconOverlay.border(overlay, shape, corners, maskSize, overlayClip, shapeMask);
        Bitmap backdrop = null;
        try {
            if (border != null) IconOverlay.validateRendered(border);
            if (background != null) {
                backdrop = IconBackground.render(background, shape, corners, maskSize, backgroundClip, shapeMask);
                IconBackground.validate(backdrop);
                // HONOR's legacy background loader requires a border, even when it is invisible.
                if (border == null) border = Bitmap.createBitmap(iconSize, iconSize, Bitmap.Config.ARGB_8888);
            }
            return build(context, title, shape, corners, clearFolderBackground, pack, cover,
                    wallpaper, border, backdrop, shapeMask,
                    targets, count, maskSize, iconSize, iconScale, filters, sizes, hideVolte, progress);
        } finally {
            if (border != null) border.recycle();
            if (backdrop != null) backdrop.recycle();
        }
    }

    private static Built build(Context context, String title, IconShape shape, int[] corners,
                               boolean clearFolderBackground, IconRepository.Pack pack,
                               Bitmap cover, File wallpaper, Bitmap border, Bitmap background,
                               Bitmap shapeMask,
                               Map<String, String> targets, int count, int maskSize, int iconSize, int iconScale,
                               List<IconFilters.Filter> filters, ExportSizes sizes, boolean hideVolte,
                               Progress progress) throws Exception {
        byte[] wallpaperBytes = wallpaper == null ? null : java.nio.file.Files.readAllBytes(wallpaper.toPath());
        if (wallpaperBytes != null) verifyWallpaper(wallpaperBytes);
        File nested = File.createTempFile("icons-", ".zip", context.getCacheDir());
        File result = File.createTempFile("theme-", ".hnt", context.getCacheDir());
        boolean complete = false;
        CRC32 nestedCrc = new CRC32();
        Map<String, Integer> expectedSizes = new java.util.LinkedHashMap<>();
        try {
            try (ZipOutputStream zip = new ZipOutputStream(
                    new java.util.zip.CheckedOutputStream(new FileOutputStream(nested), nestedCrc))) {
                int done = 0;
                for (var target : targets.entrySet()) {
                    if (!IconRepository.safeName(target.getKey())) throw new IOException(App.text(R.string.component_name_error));
                    boolean system = target.getValue().startsWith(SYSTEM_ICON);
                    int targetSize = sizes == null ? iconSize : sizes.forIcon(target.getValue(), pack.packageName);
                    expectedSizes.put(target.getKey() + ".png", targetSize);
                    byte[] originalImage = !system && filters.isEmpty() && iconScale == 100
                            ? pack.originalImage(target.getValue(), targetSize) : null;
                    if (originalImage != null) {
                        putStored(zip, target.getKey() + ".png", originalImage);
                    } else {
                        Bitmap icon = system
                                ? systemIcon(context, target.getValue().substring(SYSTEM_ICON.length()), shape, corners,
                                        shapeMask, maskSize, iconSize, filters)
                                : IconRepository.Pack.scaleArtwork(pack.render(target.getValue(), targetSize), iconScale);
                        try {
                            if (system) {
                                // HONOR leaves theme PNGs untouched, so the fallback layers are baked in here.
                                IconOverlay.draw(icon, border);
                                IconBackground.draw(icon, background);
                            }
                            putStored(zip, target.getKey() + ".png", png(icon));
                        }
                        finally { icon.recycle(); }
                    }
                    progress.update(++done, targets.size());
                }
                if (shape != IconShape.NONE) {
                    Bitmap mask = shape.mask(maskSize, corners, shapeMask, iconSize);
                    try { put(zip, "icon_mask.png", png(mask)); }
                    finally { mask.recycle(); }
                }
                // HONOR uses highlight support to retain dynamic blur for small folders.
                put(zip, "transparent_config.xml", FOLDER_GLASS.getBytes(java.nio.charset.StandardCharsets.UTF_8));
                if (border != null) put(zip, "icon_border.png", png(border));
                if (background != null) put(zip, "icon_background.png", png(background));
            }
            try (ZipOutputStream zip = new ZipOutputStream(new FileOutputStream(result))) {
                put(zip, "preview/", new byte[0]);
                put(zip, "description.xml", description(title, pack.labels()));
                if (clearFolderBackground) put(zip, LAUNCHER, folderColors());
                if (wallpaperBytes != null) {
                    put(zip, "wallpaper/", new byte[0]);
                    put(zip, "wallpaper/home_wallpaper_0.jpg", wallpaperBytes);
                    put(zip, "wallpaper/unlock_wallpaper_0.jpg", wallpaperBytes);
                }
                ZipEntry iconArchive = new ZipEntry("icons");
                iconArchive.setMethod(ZipEntry.STORED);
                iconArchive.setSize(nested.length());
                iconArchive.setCompressedSize(nested.length());
                iconArchive.setCrc(nestedCrc.getValue());
                zip.putNextEntry(iconArchive);
                try (InputStream input = new FileInputStream(nested)) { input.transferTo(zip); }
                zip.closeEntry();
                if (hideVolte) {
                    put(zip, STATUSBAR_MODULE, statusBarModule());
                }
                ByteArrayOutputStream jpeg = new ByteArrayOutputStream();
                if (!cover.compress(Bitmap.CompressFormat.JPEG, 92, jpeg)) throw new IOException(App.text(R.string.cover_encoding_error));
                put(zip, "preview/cover.jpg", jpeg.toByteArray());
                put(zip, "preview/preview_icons_0.jpg", jpeg.toByteArray());
                Bitmap small = Bitmap.createScaledBitmap(cover, 180, 320, true);
                try {
                    ByteArrayOutputStream thumbnail = new ByteArrayOutputStream();
                    if (!small.compress(Bitmap.CompressFormat.JPEG, 90, thumbnail)) throw new IOException(App.text(R.string.thumbnail_encoding_error));
                    put(zip, "preview/icon_small.jpg", thumbnail.toByteArray());
                } finally { if (small != cover) small.recycle(); }
            }
            verifyArchive(result, targets.size(), shape, corners, clearFolderBackground, maskSize,
                    wallpaper != null, border, background, shapeMask, iconSize, expectedSizes, hideVolte);
            complete = true;
            return new Built(result, count);
        } finally {
            removeTemp(nested);
            if (!complete) removeTemp(result);
        }
    }

    static Result export(Context context, String title, String filename, boolean fullPack, IconShape shape,
                         boolean clearFolderBackground,
                         IconRepository.Pack pack, List<IconRepository.App> apps,
                         Map<String, String> overrides, Bitmap cover, Uri tree, Uri replace, Progress progress) throws Exception {
        return export(context, title, filename, fullPack, shape, clearFolderBackground, pack, apps, overrides,
                cover, tree, replace, null, progress);
    }

    static Result export(Context context, String title, String filename, boolean fullPack, IconShape shape,
                         boolean clearFolderBackground, IconRepository.Pack pack, List<IconRepository.App> apps,
                         Map<String, String> overrides, Bitmap cover, Uri tree, Uri replace,
                         File wallpaper, Progress progress) throws Exception {
        return export(context, title, filename, fullPack, shape, clearFolderBackground, pack, apps, overrides,
                cover, tree, replace, wallpaper, null, false, progress);
    }

    static Result export(Context context, String title, String filename, boolean fullPack, IconShape shape,
                         boolean clearFolderBackground, IconRepository.Pack pack, List<IconRepository.App> apps,
                         Map<String, String> overrides, Bitmap cover, Uri tree, Uri replace,
                         File wallpaper, Bitmap overlay, boolean overlayAll, Progress progress) throws Exception {
        return export(context, title, filename, fullPack, shape, null, clearFolderBackground, pack, apps, overrides,
                cover, tree, replace, wallpaper, overlay, overlayAll, false, progress);
    }

    static Result export(Context context, String title, String filename, boolean fullPack, IconShape shape,
                         int[] corners, boolean clearFolderBackground, IconRepository.Pack pack,
                         List<IconRepository.App> apps, Map<String, String> overrides, Bitmap cover, Uri tree,
                         Uri replace, File wallpaper, Bitmap overlay, boolean overlayAll, boolean overlayClip,
                         Progress progress) throws Exception {
        return export(context, title, filename, fullPack, shape, corners, clearFolderBackground, pack,
                apps, overrides, cover, tree, replace, wallpaper, overlay, overlayAll, overlayClip,
                null, false, true, progress);
    }

    static Result export(Context context, String title, String filename, boolean fullPack, IconShape shape,
                         int[] corners, boolean clearFolderBackground, IconRepository.Pack pack,
                         List<IconRepository.App> apps, Map<String, String> overrides, Bitmap cover, Uri tree,
                         Uri replace, File wallpaper, Bitmap overlay, boolean overlayAll, boolean overlayClip,
                         Bitmap background, boolean backgroundAll, boolean backgroundClip, Progress progress) throws Exception {
        return export(context, title, filename, fullPack, shape, corners, clearFolderBackground, pack, apps,
                overrides, cover, tree, replace, wallpaper, overlay, overlayAll, overlayClip,
                background, backgroundAll, backgroundClip, null, progress);
    }

    static Result export(Context context, String title, String filename, boolean fullPack, IconShape shape,
                         int[] corners, boolean clearFolderBackground, IconRepository.Pack pack,
                         List<IconRepository.App> apps, Map<String, String> overrides, Bitmap cover, Uri tree,
                         Uri replace, File wallpaper, Bitmap overlay, boolean overlayAll, boolean overlayClip,
                         Bitmap background, boolean backgroundAll, boolean backgroundClip, Bitmap shapeMask,
                         Progress progress) throws Exception {
        return export(context, title, filename, fullPack, shape, corners, clearFolderBackground, pack, apps,
                overrides, cover, tree, replace, wallpaper, overlay, overlayAll, overlayClip,
                background, backgroundAll, backgroundClip, shapeMask, 100, progress);
    }

    static Result export(Context context, String title, String filename, boolean fullPack, IconShape shape,
                         int[] corners, boolean clearFolderBackground, IconRepository.Pack pack,
                         List<IconRepository.App> apps, Map<String, String> overrides, Bitmap cover, Uri tree,
                         Uri replace, File wallpaper, Bitmap overlay, boolean overlayAll, boolean overlayClip,
                         Bitmap background, boolean backgroundAll, boolean backgroundClip, Bitmap shapeMask,
                         int iconScale, Progress progress) throws Exception {
        return export(context, title, filename, fullPack, shape, corners, clearFolderBackground, pack, apps,
                overrides, cover, tree, replace, wallpaper, overlay, overlayAll, overlayClip,
                background, backgroundAll, backgroundClip, shapeMask, iconScale, List.of(), progress);
    }

    static Result export(Context context, String title, String filename, boolean fullPack, IconShape shape,
                         int[] corners, boolean clearFolderBackground, IconRepository.Pack pack,
                         List<IconRepository.App> apps, Map<String, String> overrides, Bitmap cover, Uri tree,
                         Uri replace, File wallpaper, Bitmap overlay, boolean overlayAll, boolean overlayClip,
                         Bitmap background, boolean backgroundAll, boolean backgroundClip, Bitmap shapeMask,
                         int iconScale, List<IconFilters.Filter> filters, Progress progress) throws Exception {
        return export(context, title, filename, fullPack, shape, corners, clearFolderBackground, pack, apps,
                overrides, cover, tree, replace, wallpaper, overlay, overlayAll, overlayClip, background,
                backgroundAll, backgroundClip, shapeMask, iconScale, filters, null, progress);
    }

    static Result export(Context context, String title, String filename, boolean fullPack, IconShape shape,
                         int[] corners, boolean clearFolderBackground, IconRepository.Pack pack,
                         List<IconRepository.App> apps, Map<String, String> overrides, Bitmap cover, Uri tree,
                         Uri replace, File wallpaper, Bitmap overlay, boolean overlayAll, boolean overlayClip,
                         Bitmap background, boolean backgroundAll, boolean backgroundClip, Bitmap shapeMask,
                         int iconScale, List<IconFilters.Filter> filters, Map<String, Integer> exportSizes,
                         Progress progress) throws Exception {
        return export(context, title, filename, fullPack, shape, corners, clearFolderBackground, pack, apps,
                overrides, cover, tree, replace, wallpaper, overlay, overlayAll, overlayClip,
                background, backgroundAll, backgroundClip, shapeMask, iconScale, filters, exportSizes, false, progress);
    }

    static Result export(Context context, String title, String filename, boolean fullPack, IconShape shape,
                         int[] corners, boolean clearFolderBackground, IconRepository.Pack pack,
                         List<IconRepository.App> apps, Map<String, String> overrides, Bitmap cover, Uri tree,
                         Uri replace, File wallpaper, Bitmap overlay, boolean overlayAll, boolean overlayClip,
                         Bitmap background, boolean backgroundAll, boolean backgroundClip, Bitmap shapeMask,
                         int iconScale, List<IconFilters.Filter> filters, Map<String, Integer> exportSizes,
                         boolean hideVolte, Progress progress) throws Exception {
        validateTree(context, tree);
        ContentResolver resolver = context.getContentResolver();
        Uri existing = findDocument(resolver, tree, filename);
        if (existing != null && !existing.equals(replace)) throw new IOException(context.getString(R.string.file_exists));
        Built built = build(context, title, fullPack, shape, corners, clearFolderBackground, pack, apps, overrides,
                cover, wallpaper, overlay, overlayAll, overlayClip, background, backgroundAll, backgroundClip,
                shapeMask, iconScale, filters, exportSizes, hideVolte, progress);
        File result = built.file();
        Uri created = null;
        try {
            existing = findDocument(resolver, tree, filename);
            if (existing != null && !existing.equals(replace)) throw new IOException(context.getString(R.string.file_exists));
            if (existing != null) {
                replaceVerified(context, existing, result);
                return new Result(existing, built.apps(), filename, clearFolderBackground, result.length());
            }
            Uri parent = DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree));
            created = DocumentsContract.createDocument(resolver, parent, "application/octet-stream", filename);
            if (created == null) throw new IOException(App.text(R.string.document_create_error));
            if (!filename.equals(documentName(resolver, created))) throw new IOException(context.getString(R.string.file_exists));
            try (InputStream input = new FileInputStream(result);
                 OutputStream output = require(resolver.openOutputStream(created, "wt"))) {
                input.transferTo(output);
            }
            byte[] expected;
            try (InputStream input = new FileInputStream(result)) { expected = digest(input); }
            try (InputStream input = require(resolver.openInputStream(created))) {
                if (!MessageDigest.isEqual(expected, digest(input))) throw new IOException(App.text(R.string.integrity_error));
            }
            return new Result(created, built.apps(), filename, clearFolderBackground, result.length());
        } catch (Exception error) {
            if (created != null) {
                try {
                    if (!DocumentsContract.deleteDocument(resolver, created)) {
                        error.addSuppressed(new IOException(App.text(R.string.incomplete_file_error) + created));
                    }
                } catch (Exception cleanup) {
                    error.addSuppressed(cleanup);
                }
            }
            throw error;
        } finally {
            removeTemp(result);
        }
    }

    private static byte[] folderColors() throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (ZipOutputStream zip = new ZipOutputStream(bytes)) {
            byte[] xml = FOLDER_COLORS.getBytes(java.nio.charset.StandardCharsets.UTF_8);
            // CardFolderUtils tints the preview mask with this launcher-local color in both modes.
            put(zip, "theme.xml", xml);
            put(zip, "night/theme.xml", xml);
        }
        return bytes.toByteArray();
    }

    static void replaceVerified(Context context, Uri uri, File replacement) throws Exception {
        ContentResolver resolver = context.getContentResolver();
        File backup = File.createTempFile("original-theme-", ".hnt", context.getFilesDir());
        boolean keepBackup = false;
        try {
            try (InputStream input = require(resolver.openInputStream(uri));
                 OutputStream output = new FileOutputStream(backup)) { input.transferTo(output); }
            try {
                writeVerified(resolver, uri, replacement);
            } catch (Exception error) {
                try { writeVerified(resolver, uri, backup); }
                catch (Exception restore) {
                    keepBackup = true;
                    error.addSuppressed(new IOException(App.text(R.string.theme_restore_error)
                            + backup.getAbsolutePath(), restore));
                }
                throw error;
            }
        } finally { if (!keepBackup) removeTemp(backup); }
    }

    private static void writeVerified(ContentResolver resolver, Uri uri, File file) throws Exception {
        try (InputStream input = new FileInputStream(file);
             OutputStream output = require(resolver.openOutputStream(uri, "wt"))) { input.transferTo(output); }
        try (InputStream input = new FileInputStream(file);
             InputStream written = require(resolver.openInputStream(uri))) {
            if (!MessageDigest.isEqual(digest(input), digest(written))) {
                throw new IOException(App.text(R.string.integrity_error));
            }
        }
    }

    static String credits(List<String> packs) {
        String names = String.join(", ", packs.stream().map(label -> "«" + label + "»").toList());
        return packs.size() == 1
                ? App.text(R.string.credits_single_prefix) + names + App.text(R.string.credits_single_suffix)
                        + App.text(R.string.personal_use)
                : App.text(R.string.credits_multi_prefix) + names + App.text(R.string.credits_multi_suffix)
                        + App.text(R.string.personal_use);
    }

    private static byte[] description(String title, List<String> packs) throws IOException {
        StringWriter writer = new StringWriter();
        XmlSerializer xml = Xml.newSerializer();
        xml.setOutput(writer);
        xml.startDocument("UTF-8", true);
        xml.startTag(null, "HnTheme");
        String[][] fields = {{"title", title}, {"title-cn", title}, {"author", "Icon Foundry by ToLive"},
                {"designer", "Icon Foundry by ToLive"}, {"version", "12"}, {"font", "Default"}, {"font-cn", "Default"},
                {"briefInfo", credits(packs)}};
        for (String[] field : fields) xml.startTag(null, field[0]).text(field[1]).endTag(null, field[0]);
        xml.endTag(null, "HnTheme").endDocument();
        return writer.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8);
    }

    static List<String> coverIcons(IconRepository.Pack pack, List<IconRepository.App> apps,
                                   Map<String, String> overrides) {
        String[][] slots = {
                {"com.hihonor.contacts", "com.huawei.contacts", "com.google.android.contacts", "com.android.contacts"},
                {"com.hihonor.contacts", "com.huawei.contacts", "com.google.android.dialer", "com.android.dialer", "com.android.contacts"},
                {"com.hihonor.camera", "com.huawei.camera", "com.google.android.GoogleCamera", "com.android.camera", "com.android.camera2"},
                {"com.hihonor.photos", "com.hihonor.gallery", "com.huawei.photos", "com.android.gallery3d", "com.google.android.apps.photos"},
                {"com.google.android.apps.messaging", "com.android.mms", "com.hihonor.mms", "com.huawei.mms"},
                {"com.android.chrome", "com.brave.browser", "com.hihonor.browser", "com.huawei.browser", "com.android.browser", "org.mozilla.firefox"},
                {"com.android.settings"},
                {"com.hihonor.calendar", "com.huawei.calendar", "com.google.android.calendar", "com.android.calendar"},
                {"com.android.deskclock", "com.hihonor.deskclock", "com.huawei.deskclock", "com.google.android.deskclock"},
                {"com.hihonor.filemanager", "com.huawei.hidisk", "com.google.android.apps.nbu.files", "com.android.documentsui"},
                {"com.hihonor.hnmusicplayer", "com.hihonor.music", "com.huawei.music", "com.spotify.music", "com.google.android.apps.youtube.music"},
                {"com.hihonor.email", "com.android.email", "com.google.android.gm", "com.microsoft.office.outlook"}
        };
        List<String> result = new ArrayList<>();
        java.util.Set<String> used = new java.util.HashSet<>();
        java.util.Set<String> excluded = new java.util.HashSet<>();
        for (IconRepository.App app : apps) {
            if ("".equals(overrides.get(app.key()))) {
                String automatic = pack.automatic(app);
                if (automatic != null) excluded.add(IconRepository.resourceName(automatic));
            }
        }
        for (int slot = 0; slot < slots.length; slot++) {
            String selected = null;
            boolean explicit = false;
            for (String packageName : slots[slot]) {
                final int category = slot;
                List<IconRepository.App> candidates = apps.stream()
                        .filter(app -> app.component().getPackageName().equals(packageName))
                        .filter(app -> coverActivity(app.component(), category))
                        .sorted(java.util.Comparator.comparing(IconRepository.App::key)).toList();
                if (candidates.isEmpty()) continue;
                for (IconRepository.App candidate : candidates) {
                    if (overrides.containsKey(candidate.key())) {
                        selected = pack.selected(candidate, overrides);
                        explicit = true;
                        break;
                    }
                    selected = pack.automatic(candidate);
                    if (selected != null) break;
                }
                if (explicit || selected != null) break;
            }
            if (selected == null && !explicit) {
                if (slot < 2) {
                    String activity = "com.android.contacts.activities."
                            + (slot == 0 ? "PeopleActivity" : "DialtactsActivity");
                    selected = pack.mappings.get("com.android.contacts/" + activity);
                }
                if (selected == null) for (String packageName : slots[slot]) {
                    // Contacts and Phone share an OEM package, so its baseline cannot represent both.
                    if (slot == 1 && packageName.endsWith(".contacts")) continue;
                    selected = pack.byPackage.get(packageName);
                    if (selected != null) break;
                }
            }
            if (selected != null && !excluded.contains(IconRepository.resourceName(selected))
                    && used.add(IconRepository.resourceName(selected))) result.add(selected);
        }
        for (String name : pack.icons.keySet().stream().sorted(java.util.Comparator.comparing(
                IconRepository::resourceName, String.CASE_INSENSITIVE_ORDER)
                .thenComparing(java.util.Comparator.naturalOrder())).toList()) {
            if (result.size() == 12) break;
            String resource = IconRepository.resourceName(name);
            if (!excluded.contains(resource) && used.add(resource)) result.add(name);
        }
        return result;
    }

    private static boolean coverActivity(android.content.ComponentName component, int slot) {
        if (slot > 1 || !component.getPackageName().endsWith(".contacts")) return true;
        String name = component.getClassName().toLowerCase(Locale.ROOT);
        return slot == 0 ? name.endsWith(".peopleactivity") : name.endsWith(".dialtactsactivity");
    }

    static Bitmap cover(IconRepository.Pack pack, List<IconRepository.App> apps, Map<String, String> overrides)
            throws IOException {
        return cover(pack, apps, overrides, null);
    }

    static Bitmap cover(IconRepository.Pack pack, List<IconRepository.App> apps, Map<String, String> overrides,
                        Bitmap overlay) throws IOException {
        return cover(pack, apps, overrides, overlay, false);
    }

    static Bitmap cover(IconRepository.Pack pack, List<IconRepository.App> apps, Map<String, String> overrides,
                        Bitmap overlay, boolean overlayClip) throws IOException {
        return cover(pack, apps, overrides, overlay, overlayClip, null);
    }

    static Bitmap cover(IconRepository.Pack pack, List<IconRepository.App> apps, Map<String, String> overrides,
                        Bitmap overlay, boolean overlayClip, Bitmap background) throws IOException {
        return cover(pack, apps, overrides, overlay, overlayClip, background, 100);
    }

    static Bitmap cover(IconRepository.Pack pack, List<IconRepository.App> apps, Map<String, String> overrides,
                        Bitmap overlay, boolean overlayClip, Bitmap background, int iconScale) throws IOException {
        Bitmap bitmap = Bitmap.createBitmap(720, 1280, Bitmap.Config.ARGB_8888);
        Canvas canvas = new Canvas(bitmap);
        canvas.drawColor(Color.BLACK);
        Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
        paint.setColor(Color.rgb(255, 193, 7));
        paint.setTextSize(42);
        canvas.drawText("ICON FOUNDRY", 50, 130, paint);
        paint.setColor(Color.WHITE);
        paint.setTextSize(28);
        canvas.drawText(android.text.TextUtils.ellipsize("HONOR / " + pack.label, new android.text.TextPaint(paint),
                620, android.text.TextUtils.TruncateAt.END).toString(), 50, 190, paint);
        int index = 0;
        try {
            for (String selected : coverIcons(pack, apps, overrides)) {
                Bitmap icon = IconRepository.Pack.scaleArtwork(pack.render(selected, 140), iconScale);
                try {
                    IconOverlay.draw(icon, overlay, overlayClip);
                    IconBackground.draw(icon, background);
                    canvas.drawBitmap(icon, 60 + (index % 3) * 230, 290 + (index / 3) * 230, paint);
                } finally { icon.recycle(); }
                index++;
            }
            return bitmap;
        } catch (IOException | RuntimeException error) {
            bitmap.recycle();
            throw error;
        }
    }

    static Bitmap readCover(ContentResolver resolver, Uri uri) throws IOException {
        return readImage(resolver, uri, 1600);
    }

    static Bitmap readWallpaper(ContentResolver resolver, Uri uri) throws IOException {
        return readImage(resolver, uri, 3200);
    }

    private static Bitmap readImage(ContentResolver resolver, Uri uri, int maximum) throws IOException {
        android.graphics.ImageDecoder.Source source = android.graphics.ImageDecoder.createSource(resolver, uri);
        return android.graphics.ImageDecoder.decodeBitmap(source, (decoder, info, src) -> {
            decoder.setAllocator(android.graphics.ImageDecoder.ALLOCATOR_SOFTWARE);
            int width = info.getSize().getWidth(), height = info.getSize().getHeight();
            float scale = Math.min(1f, (float) maximum / Math.max(width, height));
            decoder.setTargetSize(Math.max(1, Math.round(width * scale)), Math.max(1, Math.round(height * scale)));
        });
    }

    static Bitmap cropCover(Bitmap original, float centreX, float centreY, float zoom) {
        Bitmap cover = Bitmap.createBitmap(720, 1280, Bitmap.Config.ARGB_8888);
        Canvas canvas = new Canvas(cover);
        canvas.drawColor(Color.BLACK);
        float scale = Math.max(720f / original.getWidth(), 1280f / original.getHeight()) * zoom;
        float width = original.getWidth() * scale, height = original.getHeight() * scale;
        float left = Math.max(720 - width, Math.min(0, 360 - centreX * width));
        float top = Math.max(1280 - height, Math.min(0, 640 - centreY * height));
        android.graphics.RectF dest = new android.graphics.RectF(left, top, left + width, top + height);
        canvas.drawBitmap(original, null, dest, new Paint(Paint.FILTER_BITMAP_FLAG));
        return cover;
    }

    static void verifyArchive(File file, int targetCount, IconShape shape, boolean clearFolderBackground) throws IOException {
        verifyArchive(file, targetCount, shape, clearFolderBackground, IconShape.SIZE - 2 * IconShape.INSET);
    }

    static void verifyArchive(File file, int targetCount, IconShape shape, boolean clearFolderBackground,
                              int maskSize) throws IOException {
        verifyArchive(file, targetCount, shape, clearFolderBackground, maskSize, false);
    }

    static void verifyArchive(File file, int targetCount, IconShape shape, boolean clearFolderBackground,
                              int maskSize, boolean wallpaper) throws IOException {
        verifyArchive(file, targetCount, shape, clearFolderBackground, maskSize, wallpaper, null);
    }

    static void verifyArchive(File file, int targetCount, IconShape shape, boolean clearFolderBackground,
                              int maskSize, boolean wallpaper, Bitmap overlay) throws IOException {
        verifyArchive(file, targetCount, shape, null, clearFolderBackground, maskSize, wallpaper, overlay);
    }

    static void verifyArchive(File file, int targetCount, IconShape shape, int[] corners, boolean clearFolderBackground,
                              int maskSize, boolean wallpaper, Bitmap overlay) throws IOException {
        verifyArchive(file, targetCount, shape, corners, clearFolderBackground, maskSize, wallpaper, overlay, null);
    }

    static void verifyArchive(File file, int targetCount, IconShape shape, int[] corners, boolean clearFolderBackground,
                              int maskSize, boolean wallpaper, Bitmap overlay, Bitmap background) throws IOException {
        verifyArchive(file, targetCount, shape, corners, clearFolderBackground, maskSize, wallpaper, overlay, background, null);
    }

    static void verifyArchive(File file, int targetCount, IconShape shape, int[] corners, boolean clearFolderBackground,
                              int maskSize, boolean wallpaper, Bitmap overlay, Bitmap background, Bitmap shapeMask) throws IOException {
        verifyArchive(file, targetCount, shape, corners, clearFolderBackground, maskSize, wallpaper, overlay,
                background, shapeMask, IconShape.SIZE);
    }

    static void verifyArchive(File file, int targetCount, IconShape shape, int[] corners, boolean clearFolderBackground,
                              int maskSize, boolean wallpaper, Bitmap overlay, Bitmap background, Bitmap shapeMask,
                              int iconSize) throws IOException {
        verifyArchive(file, targetCount, shape, corners, clearFolderBackground, maskSize, wallpaper,
                overlay, background, shapeMask, iconSize, null);
    }

    static void verifyArchive(File file, int targetCount, IconShape shape, int[] corners, boolean clearFolderBackground,
                              int maskSize, boolean wallpaper, Bitmap overlay, Bitmap background, Bitmap shapeMask,
                              int iconSize, Map<String, Integer> expectedSizes) throws IOException {
        verifyArchive(file, targetCount, shape, corners, clearFolderBackground, maskSize, wallpaper, overlay,
                background, shapeMask, iconSize, expectedSizes, false);
    }

    static void verifyArchive(File file, int targetCount, IconShape shape, int[] corners, boolean clearFolderBackground,
                              int maskSize, boolean wallpaper, Bitmap overlay, Bitmap background, Bitmap shapeMask,
                              int iconSize, Map<String, Integer> expectedSizes, boolean hideVolte) throws IOException {
        if (shape == IconShape.FILE && shapeMask == null) throw new IOException(App.text(R.string.mask_file_missing));
        try (ZipFile zip = new ZipFile(file)) {
            if (            zip.size() != (clearFolderBackground ? 7 : 6) + (wallpaper ? 3 : 0) + (hideVolte ? 1 : 0)
                    || zip.getEntry("description.xml") == null || zip.getEntry("icons") == null
                    || zip.getEntry("preview/cover.jpg") == null || zip.getEntry("preview/preview_icons_0.jpg") == null
                    || zip.getEntry("preview/icon_small.jpg") == null || zip.getEntry("preview/") == null) {
                throw new IOException(App.text(R.string.archive_incomplete));
            }
            verifyStatusBarModule(zip, hideVolte);
            if (wallpaper) {
                ZipEntry home = zip.getEntry("wallpaper/home_wallpaper_0.jpg");
                ZipEntry lock = zip.getEntry("wallpaper/unlock_wallpaper_0.jpg");
                if (home == null || lock == null || zip.getEntry("wallpaper/") == null) {
                    throw new IOException(App.text(R.string.wallpaper_missing));
                }
                byte[] homeBytes, lockBytes;
                try (InputStream input = zip.getInputStream(home)) { homeBytes = input.readAllBytes(); }
                try (InputStream input = zip.getInputStream(lock)) { lockBytes = input.readAllBytes(); }
                verifyWallpaper(homeBytes);
                if (!java.util.Arrays.equals(homeBytes, lockBytes)) throw new IOException(App.text(R.string.wallpaper_mismatch));
            } else if (zip.stream().anyMatch(entry -> entry.getName().startsWith("wallpaper/"))) {
                throw new IOException(App.text(R.string.wallpaper_unexpected));
            }
            ZipEntry launcher = zip.getEntry(LAUNCHER);
            if ((launcher != null) != clearFolderBackground) {
                throw new IOException(App.text(R.string.folder_setting_error));
            }
            if (launcher != null) {
                try (InputStream input = zip.getInputStream(launcher);
                     var module = new java.util.zip.ZipInputStream(input)) {
                    java.util.Set<String> expected = new java.util.HashSet<>(List.of("theme.xml", "night/theme.xml"));
                    for (ZipEntry entry; (entry = module.getNextEntry()) != null;) {
                        if (!expected.remove(entry.getName()) || !FOLDER_COLORS.equals(
                                new String(module.readNBytes(4096), java.nio.charset.StandardCharsets.UTF_8))) {
                            throw new IOException(App.text(R.string.folder_module_error));
                        }
                    }
                    if (!expected.isEmpty()) throw new IOException(App.text(R.string.folder_module_incomplete));
                }
            }
            try (var nested = new java.util.zip.ZipInputStream(zip.getInputStream(zip.getEntry("icons")))) {
                int count = 0;
                boolean hasMask = false;
                boolean hasOverlay = false;
                boolean hasBackground = false;
                boolean hasFolderGlass = false;
                byte[] buffer = new byte[8192];
                java.util.Set<String> seen = new java.util.HashSet<>();
                for (ZipEntry entry; (entry = nested.getNextEntry()) != null;) {
                    String name = entry.getName();
                    if (name.equals("transparent_config.xml")) {
                        if (hasFolderGlass || !FOLDER_GLASS.equals(new String(
                                nested.readNBytes(4096), java.nio.charset.StandardCharsets.UTF_8))) {
                            throw new IOException(App.text(R.string.folder_glass_error));
                        }
                        hasFolderGlass = true;
                        continue;
                    }
                    if (name.equals("icon_background.png")) {
                        if (hasBackground || background == null) throw new IOException(App.text(R.string.background_archive_error));
                        byte[] bytes = nested.readNBytes(iconSize * iconSize * 4 + 65536);
                        Bitmap actual = BitmapFactory.decodeByteArray(bytes, 0, bytes.length);
                        if (actual == null) throw new IOException(App.text(R.string.background_archive_error));
                        try {
                            if (!IconRepository.Pack.samePixels(actual, background)) {
                                throw new IOException(App.text(R.string.background_archive_error));
                            }
                        } finally { actual.recycle(); }
                        hasBackground = true;
                        continue;
                    }
                    if (name.equals("icon_border.png")) {
                        if (hasOverlay || overlay == null) throw new IOException(App.text(R.string.overlay_archive_error));
                        byte[] bytes = nested.readNBytes(iconSize * iconSize * 4 + 65536);
                        Bitmap actual = BitmapFactory.decodeByteArray(bytes, 0, bytes.length);
                        if (actual == null) throw new IOException(App.text(R.string.overlay_archive_error));
                        try {
                            if (!IconRepository.Pack.samePixels(actual, overlay)) {
                                throw new IOException(App.text(R.string.overlay_archive_error));
                            }
                        } finally { actual.recycle(); }
                        hasOverlay = true;
                        continue;
                    }
                    if (name.equals("icon_mask.png")) {
                        if (hasMask || shape == IconShape.NONE) throw new IOException(App.text(R.string.mask_unexpected));
                        byte[] bytes = nested.readNBytes(iconSize * iconSize * 4 + 65536);
                        Bitmap mask = BitmapFactory.decodeByteArray(bytes, 0, bytes.length);
                        if (mask == null) throw new IOException(App.text(R.string.mask_read_error));
                        try {
                            if (mask.getWidth() != iconSize || mask.getHeight() != iconSize) {
                                throw new IOException(App.text(R.string.mask_size_error));
                            }
                            Bitmap expected = shape.mask(maskSize, corners, shapeMask, iconSize);
                            try {
                                if (!IconRepository.Pack.samePixels(mask, expected)) {
                                    throw new IOException(App.text(R.string.mask_shape_error));
                                }
                            } finally { expected.recycle(); }
                        } finally { mask.recycle(); }
                        hasMask = true;
                        continue;
                    }
                    if (!name.endsWith(".png") || name.contains("/")
                            || !IconRepository.safeName(name.substring(0, name.length() - 4))) {
                        throw new IOException(App.text(R.string.icon_path_error) + name);
                    }
                    BitmapFactory.Options bounds = new BitmapFactory.Options();
                    bounds.inJustDecodeBounds = true;
                    BitmapFactory.decodeStream(nested, null, bounds);
                    int expected = expectedSizes == null ? iconSize : expectedSizes.getOrDefault(name, -1);
                    if (!seen.add(name) || bounds.outWidth != expected || bounds.outHeight != expected
                            || !("image/png".equals(bounds.outMimeType) || "image/webp".equals(bounds.outMimeType))) {
                        throw new IOException(App.text(R.string.icon_image_invalid));
                    }
                    while (nested.read(buffer) != -1) { /* Validate CRC while streaming. */ }
                    count++;
                }
                if (count != targetCount) throw new IOException(App.text(R.string.icons_incomplete));
                if (!hasFolderGlass) throw new IOException(App.text(R.string.folder_glass_error));
                if (hasMask != (shape != IconShape.NONE)) throw new IOException(App.text(R.string.mask_missing));
                if (hasOverlay != (overlay != null)) throw new IOException(App.text(R.string.overlay_archive_error));
                if (hasBackground != (background != null)) throw new IOException(App.text(R.string.background_archive_error));
            }
        }
    }

    private static byte[] statusBarModule() throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (ZipOutputStream zip = new ZipOutputStream(bytes)) {
            put(zip, "res/", new byte[0]);
            put(zip, VOLTE_RESOURCE_DIRECTORY, new byte[0]);
            Bitmap transparent = Bitmap.createBitmap(VOLTE_ICON_WIDTH, VOLTE_ICON_HEIGHT, Bitmap.Config.ARGB_8888);
            try {
                transparent.eraseColor(Color.TRANSPARENT);
                byte[] image = png(transparent);
                for (String name : VOLTE_ICON_NAMES) {
                    put(zip, VOLTE_RESOURCE_DIRECTORY + name + ".png", image);
                }
            } finally {
                transparent.recycle();
            }
        }
        return bytes.toByteArray();
    }

    private static void verifyStatusBarModule(ZipFile archive, boolean expected) throws IOException {
        ZipEntry module = archive.getEntry(STATUSBAR_MODULE);
        if (module == null) {
            if (expected) throw new IOException(App.text(R.string.archive_incomplete));
            return;
        }
        if (!expected) throw new IOException(App.text(R.string.archive_incomplete));
        Set<String> remaining = new HashSet<>(List.of("res/", VOLTE_RESOURCE_DIRECTORY));
        for (String name : VOLTE_ICON_NAMES) remaining.add(VOLTE_RESOURCE_DIRECTORY + name + ".png");
        try (ZipInputStream zip = new ZipInputStream(archive.getInputStream(module))) {
            for (ZipEntry entry; (entry = zip.getNextEntry()) != null;) {
                String name = entry.getName();
                if (!remaining.remove(name)) throw new IOException(App.text(R.string.archive_incomplete));
                if (name.startsWith(VOLTE_RESOURCE_DIRECTORY) && name.endsWith(".png")) {
                    byte[] bytes = zip.readAllBytes();
                    Bitmap icon = BitmapFactory.decodeByteArray(bytes, 0, bytes.length);
                    if (icon == null) throw new IOException(App.text(R.string.archive_incomplete));
                    try {
                        if (icon.getWidth() != VOLTE_ICON_WIDTH || icon.getHeight() != VOLTE_ICON_HEIGHT) {
                            throw new IOException(App.text(R.string.archive_incomplete));
                        }
                        for (int y = 0; y < icon.getHeight(); y++) {
                            for (int x = 0; x < icon.getWidth(); x++) {
                                if (Color.alpha(icon.getPixel(x, y)) != 0) {
                                    throw new IOException(App.text(R.string.archive_incomplete));
                                }
                            }
                        }
                    } finally {
                        icon.recycle();
                    }
                }
            }
        }
        if (!remaining.isEmpty()) throw new IOException(App.text(R.string.archive_incomplete));
    }

    private static void verifyWallpaper(byte[] bytes) throws IOException {
        BitmapFactory.Options options = new BitmapFactory.Options();
        options.inJustDecodeBounds = true;
        BitmapFactory.decodeByteArray(bytes, 0, bytes.length, options);
        if (options.outWidth < 1 || options.outHeight < 1 || !"image/jpeg".equals(options.outMimeType)) {
            throw new IOException(App.text(R.string.wallpaper_read_error));
        }
    }

    static String documentName(ContentResolver resolver, Uri uri) throws IOException {
        if ("file".equals(uri.getScheme()) && uri.getPath() != null) return new File(uri.getPath()).getName();
        try (Cursor cursor = resolver.query(uri,
                new String[]{DocumentsContract.Document.COLUMN_DISPLAY_NAME}, null, null, null)) {
            if (cursor == null || !cursor.moveToFirst()) throw new IOException(App.text(R.string.document_name_error));
            return cursor.getString(0);
        }
    }

    private static IOException invalidTemplate(Context context) { return new IOException(context.getString(R.string.template_error)); }
    private static <T> T require(T object) throws IOException {
        if (object == null) throw new IOException(App.text(R.string.storage_stream_error));
        return object;
    }
    static byte[] png(Bitmap bitmap) throws IOException {
        ByteArrayOutputStream original = new ByteArrayOutputStream();
        if (!bitmap.compress(Bitmap.CompressFormat.PNG, 100, original)) {
            throw new IOException(App.text(R.string.png_encoding_error));
        }
        byte[] indexed = indexedPng(bitmap);
        return indexed != null && indexed.length < original.size() ? indexed : original.toByteArray();
    }

    private static byte[] indexedPng(Bitmap bitmap) throws IOException {
        int width = bitmap.getWidth(), height = bitmap.getHeight();
        int[] rowPixels = new int[width];
        byte[] samples = new byte[Math.multiplyExact(width, height)];
        Map<Integer, Integer> indices = new HashMap<>(256);
        int[] palette = new int[256];
        int colors = 0;
        for (int y = 0; y < height; y++) {
            bitmap.getPixels(rowPixels, 0, width, 0, y, width, 1);
            int offset = y * width;
            for (int x = 0; x < width; x++) {
                int color = rowPixels[x];
                Integer index = indices.get(color);
                if (index == null) {
                    if (colors == palette.length) return null;
                    index = colors;
                    indices.put(color, index);
                    palette[colors++] = color;
                }
                samples[offset + x] = (byte) (int) index;
            }
        }

        ByteArrayOutputStream compressed = new ByteArrayOutputStream();
        try (DeflaterOutputStream deflater = new DeflaterOutputStream(compressed)) {
            byte[] row = new byte[Math.addExact(width, 1)];
            for (int y = 0; y < height; y++) {
                row[0] = 0;
                System.arraycopy(samples, y * width, row, 1, width);
                deflater.write(row);
            }
        }

        ByteArrayOutputStream png = new ByteArrayOutputStream();
        DataOutputStream output = new DataOutputStream(png);
        output.write(new byte[]{(byte) 137, 80, 78, 71, 13, 10, 26, 10});
        ByteArrayOutputStream header = new ByteArrayOutputStream(13);
        DataOutputStream headerData = new DataOutputStream(header);
        headerData.writeInt(width);
        headerData.writeInt(height);
        headerData.writeByte(8);
        headerData.writeByte(3);
        headerData.writeByte(0);
        headerData.writeByte(0);
        headerData.writeByte(0);
        writePngChunk(output, "IHDR", header.toByteArray());

        byte[] rgb = new byte[colors * 3];
        byte[] alpha = new byte[colors];
        int alphaLength = 0;
        for (int i = 0; i < colors; i++) {
            int color = palette[i];
            rgb[i * 3] = (byte) (color >>> 16);
            rgb[i * 3 + 1] = (byte) (color >>> 8);
            rgb[i * 3 + 2] = (byte) color;
            alpha[i] = (byte) (color >>> 24);
            if (alpha[i] != (byte) 255) alphaLength = i + 1;
        }
        writePngChunk(output, "PLTE", rgb);
        if (alphaLength != 0) writePngChunk(output, "tRNS", java.util.Arrays.copyOf(alpha, alphaLength));
        writePngChunk(output, "IDAT", compressed.toByteArray());
        writePngChunk(output, "IEND", new byte[0]);
        output.flush();
        return png.toByteArray();
    }

    private static void writePngChunk(DataOutputStream output, String name, byte[] data) throws IOException {
        byte[] type = name.getBytes(java.nio.charset.StandardCharsets.US_ASCII);
        output.writeInt(data.length);
        output.write(type);
        output.write(data);
        CRC32 crc = new CRC32();
        crc.update(type);
        crc.update(data);
        output.writeInt((int) crc.getValue());
    }
    private static void put(ZipOutputStream zip, String name, byte[] bytes) throws IOException {
        zip.putNextEntry(new ZipEntry(name)); zip.write(bytes); zip.closeEntry();
    }
    private static void putStored(ZipOutputStream zip, String name, byte[] bytes) throws IOException {
        CRC32 crc = new CRC32();
        crc.update(bytes);
        ZipEntry entry = new ZipEntry(name);
        entry.setMethod(ZipEntry.STORED);
        entry.setSize(bytes.length);
        entry.setCompressedSize(bytes.length);
        entry.setCrc(crc.getValue());
        zip.putNextEntry(entry);
        zip.write(bytes);
        zip.closeEntry();
    }
    private static byte[] digest(InputStream input) throws Exception {
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        byte[] buffer = new byte[65536];
        for (int n; (n = input.read(buffer)) != -1;) digest.update(buffer, 0, n);
        return digest.digest();
    }
    private static void copyLimited(InputStream input, OutputStream output, long limit) throws IOException {
        byte[] buffer = new byte[65536];
        long total = 0;
        for (int count; (count = input.read(buffer)) != -1;) {
            total += count;
            if (total > limit) throw new IOException(App.text(R.string.sample_limit_error));
            output.write(buffer, 0, count);
        }
    }
    private static void removeTemp(File file) {
        if (file.exists() && !file.delete()) android.util.Log.w("IconManager", "Не удалён временный файл " + file);
    }
}
