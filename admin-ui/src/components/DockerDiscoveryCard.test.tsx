import React from 'react';
import { render, screen, act } from '@testing-library/react';
import { vi, describe, it, expect, beforeEach, afterEach } from 'vitest';
import axios from 'axios';
import { authContext } from '../contexts/AuthContext';
import DockerDiscoveryCard from './DockerDiscoveryCard';

vi.mock('axios', () => ({ default: { get: vi.fn() } }));
const get = axios.get as unknown as ReturnType<typeof vi.fn>;

const auth = { data: { host: 'http://cp.test', token: 'tok' } };

function renderCard(value: any = { auth }) {
    return render(
        <authContext.Provider value={value}>
            <DockerDiscoveryCard />
        </authContext.Provider>
    );
}

// let pending promise callbacks (the axios then/catch) run
async function flush() {
    await act(async () => {
        for (let i = 0; i < 5; i++) await Promise.resolve();
    });
}

describe('DockerDiscoveryCard', () => {
    beforeEach(() => {
        vi.useFakeTimers();
        get.mockReset();
    });
    afterEach(() => {
        vi.useRealTimers();
    });

    it('shows routes with their container count and servers, and skipped containers with reasons', async () => {
        get.mockResolvedValue({
            data: {
                enabled: true,
                checkedAt: Date.now(),
                routes: [{ host: 'app.test', path: '/api', containers: ['a', 'b'], servers: ['10.0.0.1:80', '10.0.0.2:80'] }],
                skipped: ['c1: host already routed by hand'],
            },
        });
        renderCard();
        await flush();
        expect(get).toHaveBeenCalledWith('http://cp.test/docker?scaleguard=true', { headers: { Authorization: 'tok' } });
        expect(screen.getByText('app.test/api')).toBeInTheDocument();
        expect(screen.getByText(/2 containers → 10\.0\.0\.1:80, 10\.0\.0\.2:80/)).toBeInTheDocument();
        expect(screen.getByText('Routes (1)')).toBeInTheDocument();
        expect(screen.getByText('Skipped (1)')).toBeInTheDocument();
        expect(screen.getByText('c1: host already routed by hand')).toBeInTheDocument();
    });

    it('says discovery is off when the backend reports it disabled', async () => {
        get.mockResolvedValue({ data: { enabled: false } });
        renderCard();
        await flush();
        expect(screen.getByText(/Discovery is off/)).toBeInTheDocument();
        expect(screen.queryByText(/Routes \(/)).not.toBeInTheDocument();
    });

    it('does not throw when routes have null or missing containers and servers', async () => {
        get.mockResolvedValue({
            data: {
                enabled: true,
                routes: [
                    { host: 'a.test', path: '/', containers: null, servers: null },
                    { host: 'b.test', path: '/' },
                ],
                skipped: null,
            },
        });
        renderCard();
        await flush();
        expect(screen.getByText('a.test/')).toBeInTheDocument();
        expect(screen.getByText('b.test/')).toBeInTheDocument();
        expect(screen.getAllByText(/0 containers → no servers/)).toHaveLength(2);
    });

    it('keeps the last data and says it is old when a refresh fails', async () => {
        get.mockResolvedValueOnce({
            data: { enabled: true, checkedAt: Date.now(), routes: [{ host: 'app.test', path: '/', containers: ['a'], servers: ['10.0.0.1:80'] }] },
        });
        get.mockRejectedValueOnce(new Error('network down'));
        renderCard();
        await flush();
        expect(screen.getByText('app.test/')).toBeInTheDocument();

        await act(async () => { vi.advanceTimersByTime(10000); });
        await flush();
        expect(screen.getByText(/Could not refresh\. Showing the data from/)).toBeInTheDocument();
        expect(screen.getByText('app.test/')).toBeInTheDocument();
        expect(screen.queryByText('Could not read Docker discovery status.')).not.toBeInTheDocument();
    });

    it('shows a plain failure message when the first read fails', async () => {
        get.mockRejectedValue(new Error('down'));
        renderCard();
        await flush();
        expect(screen.getByText('Could not read Docker discovery status.')).toBeInTheDocument();
    });

    it('does not request anything without a signed-in host and token', async () => {
        renderCard({ auth: { data: null } });
        await flush();
        expect(get).not.toHaveBeenCalled();
    });
});
