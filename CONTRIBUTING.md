# Contributing to Refract

Thanks for your interest in contributing. Bug reports, feature ideas, and pull requests are welcome.

## Reporting bugs

Open an issue with:

- What you expected to happen
- What actually happened
- Your device, browser or Android version, and app version
- Steps to reproduce, if you can

## Making changes

1. Fork the repository and create a branch from `main`.
2. Keep changes focused: one fix or feature per pull request.
3. Test the web player locally with `python server.py` and open http://localhost:8080.
4. Describe what changed and how you tested it in the pull request.

## Code notes

- The web app is plain HTML, CSS, and JavaScript: no build step.
- The Android app is a WebView wrapper under `android/`.
- Never commit signing keys, keystores, API keys, or other secrets.
