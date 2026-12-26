# VireoBrowserTV privacy policy

Source review updated November 28, 2026. Consult the source tag for your installed release.

VireoBrowserTV is an Android TV browser maintained by ReinierTutoriales and distributed through its independent GitHub repository. This policy describes the application's handling of data. Component licenses and source provenance are recorded separately in [NOTICE.md](NOTICE.md).

## Browser data

VireoBrowserTV processes pages and search queries to provide browsing. It stores browser information on your device: history, bookmarks, settings, open-tab URLs and state, previews, favicon/host information, cookies and website storage, and download records. Download records can include URL, referring page, filename, destination, size and progress. Files are saved to your chosen or configured destination.

The reviewed application source does not include a developer-operated analytics or crash-reporting service. This does not mean that no information leaves the device: the services described below receive information needed to provide their functions.

## Websites and network connections

Websites and your selected search provider receive page requests, search queries and information transmitted by WebView, such as IP address, browser headers and applicable cookies. Their policies apply. HTTP pages may transmit information without transport encryption.

VireoBrowserTV downloads and caches filters from the configured ad-block provider. By default these are EasyList, EasyPrivacy, EasyList Spanish, the uBlock Origin lists (filters, quick fixes, unbreak, badware) and two AdGuard lists (Base, Spanish/Portuguese), fetched from easylist-downloads.adblockplus.org, easylist.to, ublockorigin.github.io, ublockorigin.pages.dev, cdn.jsdelivr.net, filters.adtidy.org and raw.githubusercontent.com. Those hosts receive connection information, including IP address, even when you are not visiting those websites. Automatic refresh decisions run at startup, on foreground/connectivity events and during long sessions; retry timing depends on the previous result. You can also request an update from settings.

Site icons are requested from the websites you visit, the icon hosts they reference, and the sites of your bookmarks. The internal home page uses icons bundled with the app and does not contact a Google favicon service. These requests are separate from developer analytics.

Opening source, license, support and policy links contacts GitHub or the linked provider. In the generic build, the app checks for updates by itself at most once a day (never in private mode), and you can also check from the settings screen: it requests the latest release metadata from api.github.com and, only if you choose to update, downloads the APK and SHA256SUMS.txt from the release assets on github.com. GitHub receives connection information such as your IP address and the app's user agent. The Google Play and FOSS builds do not check for updates. Android WebView, the operating system and installed device services may perform their own network activity under their policies.

## Voice and permissions

VireoBrowserTV has no voice search. It does not record audio by itself.

Websites may request camera, microphone or approximate location access. VireoBrowserTV displays prompts and uses Android permissions where required. If you allow access, websites may receive the corresponding data under their own policies. Protected-media websites may interact with device DRM facilities through WebView.

Other declared permissions support connectivity, download notifications, foreground downloads, keeping the device awake, file access on supported Android versions and package-installation flows. Declared permissions are not necessarily used in every session.

## Incognito limitations

Incognito is available on Android 9 and later and is intended to reduce ordinary browsing history. It does not hide activity from websites, search providers, network operators or the operating system.

The current source excludes private downloads from the Room download history and keeps their records in the private process. Downloaded files and saved bookmarks remain. Private tabs can still create stored tab state and previews; private WebView storage is cleared before a new private process configures its data directory on supported Android versions. This is not a guarantee of immediate removal after closing, a crash or forced termination, and it does not erase externally saved files or backups. Do not rely on private mode to prevent every local trace.

## Backup, retention and deletion

The manifest disables Android cloud backup. On Android 12 and later, the app also declares data extraction rules for cloud backup and device-to-device transfer. Device transfers depend on the Android version and manufacturer. Files saved outside app storage may be copied through other services.

Data can remain until removed through available browser controls or Android app-data settings. Clearing browser cache does not necessarily remove history, bookmarks, cookies, tab state or downloaded files. Clearing app data or uninstalling may remove app-private data, but externally saved downloads, backups and information held by websites/providers require separate deletion. System/provider policies control backup retention.

## Children and updates

Parents and guardians should supervise minors' browsing. Websites and device services apply their own age restrictions and data practices. VireoBrowserTV does not control those providers' collection.

This policy will be updated when the distributed application's behavior changes. Review it together with the source and release notes for your installed version.

## Contact

Contact the maintainer through [VireoBrowserTV issues](https://github.com/ReinierTutoriales/VireoBrowserTV/issues). Issues are public: do not post browsing history, credentials, personal files or other sensitive information. GitHub's policy applies to information submitted there.
