import { StrictMode } from 'react';
import { createRoot } from 'react-dom/client';
import { App } from './App';
import './fonts.css';
import './styles.css';
import { installTrustedTypes } from './trustedTypes';

installTrustedTypes();

const root = document.getElementById('root');
if (!root) {
  throw new Error('the page has no #root to mount into');
}
createRoot(root).render(
  <StrictMode>
    <App />
  </StrictMode>,
);
