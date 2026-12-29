import React from 'react';
import { render, screen, act, fireEvent } from '@testing-library/react';
import { MemoryRouter } from 'react-router-dom';
import { vi, describe, it, expect, beforeEach } from 'vitest';
import axios from 'axios';
import { authContext } from '../../contexts/AuthContext';
import DataSharing from './DataSharing';

vi.mock('axios', () => {
    const call: any = vi.fn();
    call.get = vi.fn();
    call.post = vi.fn();
    return { default: call };
});
const call = axios as unknown as ReturnType<typeof vi.fn> & { get: ReturnType<typeof vi.fn> };

const auth = { data: { host: 'http://cp.test', token: 'tok' } };
const key = { id: 'SGTESTKEY', label: 'Acme', grants: { inbox: ['read'] }, expires: 0, enabled: true, created: 1 };
// what the first server version with data sharing answers: no "sftp", no "oauthClients", no storage "type"
const older = {
    connections: [{ id: 'c1', name: 'main', endpoint: '', region: 'us-east-1', bucket: 'real-bucket', accessKey: 'AK' }],
    shares: [{ name: 'inbox', connection: 'c1', prefix: 'partners/acme' }], keys: [key], rights: ['read', 'write', 'list', 'delete'], endpoints: [],
};

async function show(overview: any) {
    call.mockResolvedValue({ data: overview });
    call.get.mockResolvedValue({ data: { columns: [], rows: [] } });
    render(<authContext.Provider value={{ auth } as any}><MemoryRouter><DataSharing /></MemoryRouter></authContext.Provider>);
    await act(async () => { for (let i = 0; i < 5; i++) await Promise.resolve(); });
}

describe('DataSharing', () => {
    beforeEach(() => { call.mockReset(); call.get.mockReset(); });

    it('works with a server that does not know SFTP or sign-in options yet', async () => {
        await show(older);
        expect(screen.getByText('inbox')).toBeTruthy();                       // the table of storage systems
        expect(screen.getByText(/real-bucket/)).toBeTruthy();
        fireEvent.click(screen.getByRole('tab', { name: /Access keys/ }));
        expect(screen.getAllByText('Acme').length).toBeGreaterThan(0);
        fireEvent.click(screen.getByText('Edit access'));                     // associating works on an older server; sign-in options are left out
        expect(screen.getByText('Associate with storage systems')).toBeTruthy();
        expect(screen.queryByText('May use SFTP and SCP')).toBeNull();
        fireEvent.click(screen.getByRole('tab', { name: 'Settings' }));
        expect(screen.queryByText('SFTP and SCP')).toBeNull();
    });

    it('shows SFTP and sign-in options when the server has them', async () => {
        await show({ ...older, sftp: { port: 2022, running: true, fingerprint: 'SHA256:abc' }, oauthClients: [] });
        fireEvent.click(screen.getByRole('tab', { name: /Access keys/ }));
        expect(screen.getByText('Edit access')).toBeTruthy();
        expect(screen.getByText(/Keys can be shared/)).toBeTruthy();
        fireEvent.click(screen.getByRole('tab', { name: 'Settings' }));
        expect(screen.getByText('SFTP and SCP')).toBeTruthy();
        expect(screen.getByText(/SHA256:abc/)).toBeTruthy();
    });

    it('does not fail on an answer with nothing in it', async () => {
        await show({});
        expect(screen.getByText('Storage Manager')).toBeTruthy();
        expect(screen.getByText('No storage systems yet')).toBeTruthy();
        fireEvent.click(screen.getByRole('tab', { name: /Access keys/ }));    // a key can be created before any storage system
        expect(screen.getByText('Create access key')).toBeTruthy();
    });

    it('opens a storage system with its address, access and connect commands', async () => {
        await show({ ...older, endpoints: [{ sourceId: 's1', name: 'r', url: 'https://files.test', share: 'inbox', app: '' }] });
        fireEvent.click(screen.getByText('inbox'));
        expect(screen.getByText('Who has access')).toBeTruthy();
        expect(screen.getByText('Open route')).toBeTruthy();
        expect(screen.getByText(/curl -u KEY:SECRET https:\/\/files.test\//)).toBeTruthy();
    });

    it('says why an https route has no certificate and offers to request one', async () => {
        await show({ ...older, endpoints: [{ sourceId: 's1', name: 'r', url: 'https://files.test', share: 'inbox', app: '', certificate: 'failed',
            certificateMessage: "files.test doesn't resolve yet: add a DNS A record", autoCertificate: 'true' }] });
        expect(screen.getByText('No certificate')).toBeTruthy();              // in the table
        fireEvent.click(screen.getByText('inbox'));
        expect(screen.getByText(/doesn't resolve yet/)).toBeTruthy();
        expect(screen.getByText('Request certificate')).toBeTruthy();
    });

    it('offers to disassociate a route and an access key from a storage system', async () => {
        await show({ ...older, endpoints: [{ sourceId: 's1', name: 'r', url: 'https://files.test', share: 'inbox', app: '', previous: 'old backend' }] });
        fireEvent.click(screen.getByText('inbox'));
        const buttons = screen.getAllByText('Disassociate');
        expect(buttons.length).toBe(2);                                        // the route, and the key of Acme
        fireEvent.click(buttons[0]);
        expect(screen.getByText(/goes back to its earlier target/)).toBeTruthy();
        expect(screen.getByText('old backend')).toBeTruthy();
    });
});
