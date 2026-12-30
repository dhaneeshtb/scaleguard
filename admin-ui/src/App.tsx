import React from 'react';
import logo from './logo.svg';
import './App.css';
import './Modal.css';

import ThemeSwitcher from './components/Themeswitcher';
import Systems from './components/Systems';
import Stats from './components/Stats';
import Modal from './components/Modal';
import RootComponents from './components/RootComponents';
import { BrowserRouter, HashRouter, Routes, Route } from "react-router-dom";

// Hash routing is only used for the self-contained offline design preview build.
const Router = process.env.REACT_APP_HASH_ROUTER === "true" ? HashRouter : BrowserRouter;
import Home from './pages/Home';
import Layout from './Layout';
import HostGroups from './components/HostGroups';
import ManageHost from './pages/ManageHost';
import Certificates from './components/Certificates';
import { ProtectedRoute } from './components/ProtectedRoute';
import SignIn from './sign-in/SignIn';
import Landing from './landing';
import DNS from './components/DNS';
import Security from './pages/security/Security';
import ManageSource from './pages/ManageSource';
import AsyncEngines from './pages/asyncengines/AsyncEngines';
import RateLimiting from './pages/protection/RateLimiting';
import BlockedIps from './pages/protection/blocking';
import Firewall from './pages/protection/Firewall';
import AdminAudit from './pages/protection/AdminAudit';
import Alerts from './pages/platform/Alerts';
import Assistant from './pages/Assistant';
import Insights from './pages/Insights';
import BackendHealth from './pages/traffic/BackendHealth';
import Analytics from './pages/traffic/Analytics';
import Replay from './pages/traffic/Replay';
// the map libraries are large: load them only when the map is opened
const GeoMap = React.lazy(() => import('./pages/traffic/GeoMap'));
import Mirrors from './pages/traffic/Mirrors';
import Seo from './pages/traffic/Seo';
import Cluster from './pages/platform/Cluster';
import Backup from './pages/platform/Backup';
import History from './pages/platform/History';
import Functions from './pages/platform/Functions';
import Sites from './pages/platform/Sites';
import DataSharing from './pages/platform/DataSharing';
import Agents from './pages/platform/Agents';

function App() {
  return (
    // basename lets the same build run at the site root (hosted UI) or under /adminui on the server
    <Router basename={process.env.REACT_APP_HASH_ROUTER === "true" ? undefined : (process.env.PUBLIC_URL || undefined)}>
      <Routes>
        <Route path="/sign-in" element={<SignIn />} />
        <Route path="/" element={<Landing />} />
        <Route
          path="/*"
          element={
            <ProtectedRoute
              element={
                <Layout>
                  <Routes>
                    <Route path="/home" element={<Home />} />
                    <Route path="/security" element={<Security />} />
                    <Route path="/hostgroups" element={<HostGroups />} />
                    <Route path="/managehost" element={<ManageHost />} />
                    <Route path="/asyncengines" element={<AsyncEngines />} />

                    
                    <Route path="/managehost/sourcesystems/:id" element={<ManageSource />} />

                    <Route path="/managehost/:type/:id" element={<ManageHost />} />
                    <Route path="/certificates" element={<Certificates />} />
                    <Route path="/dns" element={<DNS />} />
                    <Route path="/ratelimit" element={<RateLimiting />} />
                    <Route path="/blocked" element={<BlockedIps />} />
                    <Route path="/firewall" element={<Firewall />} />
                    <Route path="/audit" element={<AdminAudit />} />
                    <Route path="/alerts" element={<Alerts />} />
                    <Route path="/assistant" element={<Assistant />} />
                    <Route path="/insights" element={<Insights />} />
                    <Route path="/backends" element={<BackendHealth />} />
                    <Route path="/analytics" element={<Analytics />} />
                    <Route path="/replay" element={<Replay />} />
                    <Route path="/geo" element={<React.Suspense fallback={null}><GeoMap /></React.Suspense>} />
                    <Route path="/mirrors" element={<Mirrors />} />
                    <Route path="/seo" element={<Seo />} />
                    <Route path="/cluster" element={<Cluster />} />
                    <Route path="/history" element={<History />} />
                    <Route path="/backup" element={<Backup />} />
                    <Route path="/functions" element={<Functions />} />
                    <Route path="/sites" element={<Sites />} />
                    <Route path="/data-sharing" element={<DataSharing />} />
                    <Route path="/storage" element={<DataSharing />} />
                    <Route path="/agents" element={<Agents />} />
                  </Routes>
                </Layout>
              }
            />
          }
        />
      </Routes>
    </Router>
  );
}

export default App;
