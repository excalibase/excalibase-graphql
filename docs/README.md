# Excalibase GraphQL Documentation

This directory contains the source files for the Excalibase GraphQL documentation website, built with [MkDocs Material](https://squidfunk.github.io/mkdocs-material/).

## 🌐 Live Documentation

Visit the documentation at: **https://excalibase.github.io/excalibase-graphql/**

## 🛠️ Local Development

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

## 📁 Structure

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

## 🎨 Customization

### CSS

Custom styles are in `stylesheets/extra.css` and include:

- Enhanced code blocks with syntax highlighting
- Feature cards and grids
- Admonition and table styling
- Feature cards, quick start steps and status markers
- Badge styles and API endpoint styling

### JavaScript

Custom JavaScript is in `javascripts/extra.js` and includes:

- Smooth scrolling for anchor links
- Table responsiveness
- Ctrl/Cmd + K to focus the search
- External link indicators

## 📝 Contributing

1. **Edit documentation files** in the `docs/` directory
2. **Test locally** with `mkdocs serve`
3. **Commit changes** - GitHub Actions will automatically deploy
4. **Check the live site** at https://excalibase.github.io/excalibase-graphql/

## 🚀 Deployment

The documentation is automatically deployed to GitHub Pages via GitHub Actions when changes are pushed to the `main` branch.

The deployment workflow (`.github/workflows/docs.yml`) handles:

- Building the MkDocs site
- Publishing to GitHub Pages
- Caching dependencies for faster builds

## 🔧 Configuration

The main configuration is in `mkdocs.yml` at the repository root. Key features enabled:

- **Material theme** with dark/light mode toggle
- **Navigation tabs** for better organization
- **Search** with highlighting and suggestions
- **Code copy buttons** and syntax highlighting
- **Social links** to GitHub and Docker Hub

## 📚 MkDocs Material Features

This documentation uses many advanced MkDocs Material features:

- **Admonitions** for notes, warnings, and tips
- **Code blocks** with syntax highlighting
- **Tables** with the site's table styling
- **Tabs** for organizing content
- **Icons and emojis** for visual appeal
- **Dark/light theme** toggle
- **Mobile responsive** design

## 🎯 Writing Tips

- Use **admonitions** for important information:
  ```markdown
  !!! note "Title"
      Your note content here
  ```

- Create **feature cards** with custom CSS:
  ```html
  <div class="feature-grid">
  <div class="feature-card">
  <h3>Feature Name</h3>
  <p>Description</p>
  </div>
  </div>
  ```

- Use the **status markers** the stylesheet defines (`status-available`, `status-development`, `status-planned`) for a
  short label.

## 🆘 Troubleshooting

### Common Issues

- **Build failures**: Check Python version and dependencies
- **Theme not loading**: Ensure `mkdocs-material` is installed
- **CSS not applying**: Check file paths in `mkdocs.yml`
- **Local server not starting**: Try `mkdocs serve --dev-addr=0.0.0.0:8000`

### Getting Help

- Check the [MkDocs Material documentation](https://squidfunk.github.io/mkdocs-material/)
- Review the [GitHub Issues](https://github.com/excalibase/excalibase-graphql/issues)
- Ask questions in our [Discord community](https://discord.gg/excalibase) 