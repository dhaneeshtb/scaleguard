import React from 'react';
import { render, screen } from '@testing-library/react';
import { MemoryRouter } from 'react-router-dom';
import AuthProvider from '../contexts/AuthContext';
import SignIn from './SignIn';

function renderSignIn() {
  return render(
    <MemoryRouter>
      <AuthProvider>
        <SignIn />
      </AuthProvider>
    </MemoryRouter>
  );
}

test('sign-in page shows its username, password and control plane fields', () => {
  renderSignIn();
  expect(screen.getByRole('heading', { name: 'Welcome back' })).toBeInTheDocument();
  expect(screen.getByLabelText('Admin username')).toHaveAttribute('name', 'username');
  expect(screen.getByLabelText('Password')).toHaveAttribute('type', 'password');
  expect(screen.getByLabelText('Control plane URL')).toHaveAttribute('name', 'hostURL');
  expect(screen.getByRole('button', { name: /sign in/i })).toHaveAttribute('type', 'submit');
});
