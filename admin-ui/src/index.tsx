import React from 'react';
import ReactDOM from 'react-dom/client';
import './index.css';
import App from './App';
import reportWebVitals from './reportWebVitals';
import { ThemeProvider } from './contexts/Themeprovider';
import { Toaster } from './components/ui/kit';
import AuthProvider from './contexts/AuthContext';
import { SystemContextProvider } from './contexts/SystemContext';

const root = ReactDOM.createRoot(
  document.getElementById('root') as HTMLElement
);

root.render(
  <React.StrictMode>
    <ThemeProvider>
      <AuthProvider>
        <SystemContextProvider>
          <App />
        </SystemContextProvider>
      </AuthProvider>
      <Toaster />
    </ThemeProvider>
  </React.StrictMode>
);

reportWebVitals();
