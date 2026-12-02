# Kuantum website

The public download page for Kuantum. Plain static HTML, CSS and a little JavaScript: no
framework, no build step, no npm. It's deployed to Vercel with the Vercel CLI straight from this
folder (not from git), so the APK in `downloads/` is uploaded even though the repo ignores `*.apk`.

```
website/
├── index.html            the page (holds no-JS fallback values for the current release)
├── release.json          current release: version, file, size, sha256, notes
├── downloads/            the APK (one at a time; not committed to git)
├── assets/               styles.css, app.js, icons, screenshots (WebP)
├── vercel.json           headers: caching, APK content type, CSP and other security headers
├── .vercelignore         keeps scripts/ and this README out of the deployment
└── scripts/prepare-release.sh
```

## Preview locally

From the repository root:

```sh
python3 -m http.server -d website 8000
```

Then open http://localhost:8000. (The security headers in `vercel.json` only apply on Vercel.)

## Release a new version

1. Build the release as usual so that `dist/kuantum-X.Y.Z-.../` contains `Kuantum-X.Y.Z-....apk`
   (plus `RELEASE_NOTES.md` and `SHA256SUMS`).
2. Update the site:

   ```sh
   website/scripts/prepare-release.sh dist/kuantum-0.1.0-alpha.3
   ```

   This copies the APK into `website/downloads/` (deleting older APKs), checks it against
   `SHA256SUMS`, computes its size and SHA-256, takes the version from the file name and the notes
   from the "What's new" bullets in `RELEASE_NOTES.md` (sections named "Under the hood" are
   skipped; if there are no bullets the previous notes are kept), and writes `release.json`. It
   also refreshes the fallback values in `index.html`, so the page is right even without
   JavaScript. Edit `release.json` by hand afterwards if you want shorter notes.
3. Preview (above), then deploy:

   ```sh
   cd website && npx vercel --prod
   ```

### First deployment

`npx` downloads the Vercel CLI on demand (needs Node.js). Or install it once yourself with
`npm i -g vercel` and use `vercel` instead of `npx vercel`.

```sh
cd website
npx vercel login      # once per machine
npx vercel link       # once: create or pick the Vercel project; choose this folder as the root
npx vercel --prod
```

When asked about settings, keep the defaults: no framework, no build command, output directory
is the folder itself. `vercel link` creates a `.vercel/` folder here; don't commit it.

### Domain

Add your own domain in the Vercel dashboard under *Project → Settings → Domains*. Nothing in the
site hard-codes a domain.

## Editing the page

- Colours, font (Outfit) and shapes follow the app's Material 3 Expressive theme
  (`android/app/src/main/java/app/kuantum/ui/theme/Theme.kt`). Light and dark mode follow the
  system setting.
- `assets/` is served with a one-year immutable cache. After changing `styles.css` or `app.js`,
  bump the `?v=` number where `index.html` references them. For a changed screenshot, use a new
  file name.
- Screenshots come from `docs/screenshots/`, resized to 540 px wide WebP:
  `python3 -c "from PIL import Image; im=Image.open('in.png'); im.resize((540, round(540*im.height/im.width)), Image.LANCZOS).save('out.webp', quality=82, method=6)"`
- The page loads no third-party scripts and has no analytics. The only external requests are
  for the Outfit font from Google Fonts.
