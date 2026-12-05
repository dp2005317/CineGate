# CineGate Download Website

This folder contains the standalone download landing page for **CineGate** (`index.html`), ready to publish for free on **GitHub Pages**, **Netlify Drop**, or **Cloudflare Pages**.

## How to Publish & Serve Your APK

1. **Generate the APK:** In Google AI Studio, open the **Settings** menu and generate/download your Android APK.
2. **Place the APK in this folder:** Rename the downloaded file to `CineGate-v1.0.apk` and copy it into this `docs/` folder next to `index.html`.
3. **Host the website:**
   - **GitHub Pages (recommended):** Push this project to GitHub, open your repository's **Settings → Pages**, set **Source** to `Deploy from a branch`, choose `main` and folder `/docs`, and click **Save**. Your download page will go live at `https://<your-username>.github.io/<repo-name>/`.
   - **Netlify Drop:** Drag and drop the `docs/` folder onto [app.netlify.com/drop](https://app.netlify.com/drop) to get a live download URL immediately.
