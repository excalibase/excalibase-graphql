# Excalibase GraphQL Documentation

This directory contains the source files for the Excalibase GraphQL documentation website, built with [MkDocs Material](https://squidfunk.github.io/mkdocs-material/).

## Live Documentation

Visit the documentation at: **https://excalibase.github.io/excalibase-graphql/**

## Local Development

### Prerequisites

- Python 3.11+
- pip

### Setup

Run these from the repository root: `mkdocs.yml` and `requirements.txt` are there, not in `docs/`.

1. **Install dependencies:**
   ```bash
   pip install -r requirements.txt
   ```

2. **Serve locally:**
   ```bash
   mkdocs serve
   ```

3. **Access locally:**
   ```
   http://localhost:8000
   ```

### Building

To build the static site:

```bash
mkdocs build
```

The generated site will be in the `site/` directory of the repository root.

## Structure

```
docs/
├── index.md                 # Homepage
├── quick-start.md, quickstart/   # Getting started guides
├── choose-your-protocol.md  # GraphQL or REST
├── graphql/, rest/          # Protocol guides
├── features/                # Feature documentation
├── databases/               # PostgreSQL, MySQL, MongoDB and DocumentDB
├── deploy/                  # Run the engine on your own
├── database-compatibility.md, sdk.md, testing.md, CONTRIBUTING.md
├── schemas/                 # JSON schema of the permission document
├── stylesheets/             # Custom CSS
└── javascripts/             # Custom JavaScript
```

The navigation is the `nav:` list in `mkdocs.yml`; add a page there to show it in the menu.

## Contributing

1. **Edit documentation files** in the `docs/` directory
2. **Test locally** with `mkdocs serve`
3. **Commit changes** - GitHub Actions will automatically deploy
4. **Check the live site** at https://excalibase.github.io/excalibase-graphql/

## Deployment

The documentation is automatically deployed to GitHub Pages via GitHub Actions when changes are pushed to the `main` branch.

The deployment workflow (`.github/workflows/docs.yml`) handles:

- Building the MkDocs site
- Publishing to GitHub Pages
- Caching dependencies for faster builds

## Troubleshooting

### Common Issues

- **Build failures**: Check Python version and dependencies
- **Theme not loading**: Ensure `mkdocs-material` is installed
- **CSS not applying**: Check file paths in `mkdocs.yml`
- **Local server not starting**: Try `mkdocs serve --dev-addr=0.0.0.0:8000`
