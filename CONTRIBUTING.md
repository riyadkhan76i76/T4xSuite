# Contributing to T4xSuite

Thank you for your interest in contributing to **T4xSuite**! Whether you are reporting a bug, requesting a feature, fixing issues in the Kotlin/Rust source code, improving the UI, or publishing a new `.t4x` module to the Hub Store, we welcome your contributions.

> **Responsible & Authorized Use:** T4xSuite is built exclusively for authorized security testing, research, and education. All contributions, modules, payloads, and documentation must adhere to ethical security standards.

---

## Table of Contents
1. [Reporting Bugs & Sharing Feedback](#1-reporting-bugs--sharing-feedback)
2. [Requesting New Features (`enhancement`)](#2-requesting-new-features-enhancement)
3. [Publishing `.t4x` Modules to the GitHub Store](#3-publishing-t4x-modules-to-the-github-store)
4. [Contributing Code Fixes & Pull Requests](#4-contributing-code-fixes--pull-requests)
5. [Local Building & Testing](#5-local-building--testing)
6. [Security, AI Providers & Quality Guidelines](#6-security-ai-providers--quality-guidelines)

---

## 1. Reporting Bugs & Sharing Feedback

Before opening a new issue, please search the [existing issues](https://github.com/tausifzaman/T4xSuite/issues) to see if the problem or proposal has already been reported, and add any new details there.

When submitting a bug report, please include:
- **App Version:** (e.g., `v1.6.0`)
- **Android Version & Device:** (e.g., Android 14 / 15, device model)
- **Mode:** In-App Browser or External Apps (VPN)
- **Steps to Reproduce:** Clear, step-by-step instructions
- **Expected vs. Actual Behavior:** What should happen vs. what happened (include sanitized screenshots or non-sensitive error messages if helpful)

> Remove credentials, API keys, private target URLs, and sensitive traffic/task data before posting logs or screenshots.

---

## 2. Requesting New Features (`enhancement`)

Have an idea for a new pentesting feature, UI improvement, or workflow enhancement?

1. Open a new **GitHub Issue** explaining what you were trying to do, how the feature would work, and what would make it easier.
2. Apply the **`enhancement`** label to your issue so it can be tracked and prioritized properly.
3. Keep feature proposals aligned with T4xSuite's core design principles: **lightweight, non-root, native Kotlin/Rust/Views, offline-capable, and privacy-respecting**.

---

## 3. Publishing `.t4x` Modules to the GitHub Store

Anyone can build and contribute custom **Tools** (`html_app`, `http_probe`, `regex_extract`), **Payload Packs** (`payload`), or **Wiki Guides** (`wiki`) to the official **T4xSuite Hub Store**.

### Mandatory Rules Before Submitting
1. **Read the `.t4x` Authoring Specification First:**
   Before creating or uploading any module, carefully read the full schema, security sandbox rules, icon constraints, and `window.T4x` bridge documentation here:
    **[T4xSuite `.t4x` Module Guide (`others/t4x.md`)](https://github.com/tausifzaman/T4xSuite/blob/main/others/t4x.md)**

2. **Ensure Your Module `id` Is 100% Unique (No ID Collisions):**
   - Check `store/index.json` and the existing folders (`store/tools/`, `store/payloads/`, `store/wiki/`) before choosing your `"id"`.
   - Your `"id"` **must not match or collide** with any existing module ID in the store or built-in starter modules (e.g., `crt-subdomain-finder`, `js-analyzer`, `owasp-sqli`, `t4x-module-guide`, `bug-bounty-authz-logic-playbook`).
   - Use a descriptive, lowercase slug matching `^[a-z0-9._-]{2,64}$` (for example: `graphql-introspection-auditor` or `cors-misconfig-checker`), and name your file `<id>.t4x`.

3. **Place Files in the Correct Store Structure:**
   - Save your module under the matching directory:
     - `store/tools/<id>.t4x`
     - `store/payloads/<id>.t4x`
     - `store/wiki/<id>.t4x`
   - Register your module's metadata (`id`, `type`, `name`, `version`, `author`, `description`, `path`, and optional `icon_svg` / `icon_base64`) inside **`store/index.json`**, ensuring every field matches your `.t4x` file identically.

4. **Test Locally on Device First:**
   - Import your `.t4x` file via **Hub → Import `.t4x`** in T4xSuite to verify zero JSON/schema/SVG validation errors, proper OBSIDIAN dark/gold UI rendering, and smooth execution.

---

## 4. Contributing Code Fixes & Pull Requests

This repository hosts the complete **Kotlin**, **Rust (`libt4x_core.so`)**, and **Android resources** source code inside the `T4xSuite/` directory. Every Pull Request is automatically built and checked via GitHub Actions.

### Pull Request Rules
- **Start small:** A documentation correction, bug fix, or focused UI improvement is a great place to start. Check open PRs for overlapping work and reference the relevant issue number.
- **One focused change per PR:** Keep each PR coherent and reviewable—it is the unit of review, not the unit of an entire feature. If a change has independent parts, split it into smaller PRs and note what each part depends on. If a PR is too large to review reliably, we may ask you to split it by subsystem.
- **Security, proxy/VPN, concurrency & native Rust changes stay small:** Changes affecting TLS/CA handling, VPN capture, HTTP/2 pooling, concurrency, or `rust/t4x_core` are reviewed line by line. Split them early and keep the risky part isolated.
- **Describe the change clearly:** State the problem, the behavior change, and what you tested (device/Android version or CI status). Pull requests with no description will be marked as requesting changes.
- **Keep "Allow edits by maintainers" enabled:** Leave the maintainer-edit checkbox checked on PRs from personal forks so maintainers can resolve minor conflicts or apply small polish fixes without extra back-and-forth.
- **Duplicate PRs:** When multiple PRs address the same issue, maintainers will generally prioritize the earliest complete, reviewable, and technically sound submission. Duplicate or superseded PRs may be closed with an explanation and a reference to the accepted PR. Original contributors will receive appropriate credit when their work is incorporated.
- **Do not commit build artifacts or release notes:** Never commit `build/`, `rust/**/target/`, `*.apk`, or edit release changelogs/tags—maintainers handle releases and versioning.

---

## 5. Local Building & Testing

T4xSuite builds **without Gradle**, using a standalone shell pipeline (`T4xSuite/build.sh`).

### Building on Linux / VPS / CI
```bash
cd T4xSuite
chmod +x build.sh
./build.sh 
```
