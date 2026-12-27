<h1 align="center">
  <img src="../src/main/resources/icon.png" alt="Komm icon" width="80"><br>
  Komm launcher
</h1>

<p align="center">
  <b>The small window that updates and starts <a href="../README.md">Komm</a>.</b><br>
  The Windows installer and the Linux AppImage are made from it, with <a href="https://github.com/B077AS/jpack">jpack</a>.
</p>

---

## How a start works

1. `Komm.exe`, or the AppImage, starts the launcher.
2. The launcher asks GitHub for the latest release, and downloads only the parts that changed: Java, the app, the launcher or `Komm.exe` itself.
3. **No update:** the app starts, and the launcher closes when the window of the app is there.
4. **Update:** the launcher closes, `Komm.exe` puts the new files in place and starts the app.

Good to know:

- **Updates are required.** If a new release is known but cannot be downloaded, the launcher shows an error. If GitHub cannot be reached, the
  installed version starts.
- **Updates are safe.** Each file is checked with SHA-256, and a version that cannot start is replaced by the previous one.
- **Settings stay.** An update never touches `%APPDATA%\Komm` or `~/.config/Komm`.
- **Invite links:** the launcher registers `komm://` on every start, so a link opens the app after the update check.
- **Look:** it uses the theme files of the app and the accent colour of the user. `launcher.css` only has the layout.

## Build it

You need JDK 25 and Maven. Build for Windows on Windows and for Linux on Linux.

```bash
# See the window, without network
mvn -f launcher/pom.xml javafx:run -Dlauncher.demo=true

# The launcher, then the whole install in target/jpack/
mvn -f launcher/pom.xml clean package -Pall-natives
mvn clean package -Ppackage,prod,jpack
```

- **AppImage:** needs [appimagetool](https://github.com/AppImage/appimagetool), with its path in `APPIMAGETOOL`.
- **Windows installer:** needs Inno Setup 6:

```bash
ISCC.exe /DAppVersion=<version> /DImageDir=<repo>\target\jpack\image\windows-x64 /DOutputDir=<repo>\target\installer launcher\packaging\windows\komm.iss
```

- **Another update address:** add `-Djpack.updateUrl=https://github.com/you/komm/releases/latest/download`.
- **Trying a build** registers `komm://` to that folder. Set `APPDATA` to another folder to keep your real settings out of it.
- **Java options** are in [`src/jpack/jpack.json`](../src/jpack/jpack.json). Those of `javafx:run` in the root `pom.xml` must be the same.

## Releases

Publishing a GitHub release runs `.github/workflows/release.yml`, which builds everything and adds it to the release.

- A release must have all files, also those that did not change: installed copies read `releases/latest/download/`.
- Do not raise the version in the `pom.xml` of the launcher. Then its jar stays the same, and is only downloaded when the launcher changes.
