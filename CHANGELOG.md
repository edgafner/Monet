<!-- Keep a Changelog guide -> https://keepachangelog.com -->

# Monet Changelog

## [Unreleased]

### Changed

- 📦 The IDE plugin installs and updates from dorkag.com's plugin repository (Settings → Plugins → Manage Plugin Repositories)

## [2026.3.1] - 2026-11-29

### Added

- ✨ Claude Code builds small customizations of the running IDE (tool windows, actions, status bar widgets, settings pages, Compose UI) and Monet loads them live, with no restart
- 🛟 When a new build of a customization fails to load, the last good build is put back
- 💾 Customizations come back after the IDE restarts
- 🔒 Claude Code and the IDE talk over a signed link on 127.0.0.1, and the IDE asks you to allow it first
- 🧩 Works in IntelliJ IDEA and RustRover 2026.3
