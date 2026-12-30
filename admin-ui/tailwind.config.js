/** ScaleGuard design system — "Pure Dark" */
module.exports = {
  darkMode: 'class',
  content: ["./src/**/*.{js,jsx,ts,tsx}"],
  theme: {
    extend: {
      // The type scale, in the "classic" manner: a geometric face (Poppins), text large enough to read at ease with open
      // line spacing, and figures much larger and heavier than the quiet labels above them (13 · 14 · 16 · 20 · 28 · 34).
      // The px floors keep the sizes in the compact console, where rem is 12px. Use the roles in index.css (sg-title,
      // sg-heading, sg-body, sg-label, sg-caption, sg-metric) instead of picking sizes by eye.
      fontSize: {
        '2xs': ['11px', { lineHeight: '16px', letterSpacing: '0.02em' }],                        // overlines, table headers, pills
        xs:   ['max(0.8125rem, 13px)', { lineHeight: '1.5385' }],                                 // captions, labels
        sm:   ['max(0.875rem, 14px)', { lineHeight: '1.5714' }],                                  // body
        base: ['max(1rem, 16px)', { lineHeight: '1.5', letterSpacing: '-0.005em' }],              // section and card titles
        lg:   ['max(1.25rem, 20px)', { lineHeight: '1.4', letterSpacing: '-0.01em' }],            // page titles
        xl:   ['max(1.75rem, 28px)', { lineHeight: '1.2143', letterSpacing: '-0.02em' }],         // key numbers
        '2xl': ['max(2.125rem, 34px)', { lineHeight: '1.1765', letterSpacing: '-0.022em' }],      // the one headline number or name
      },
      maxWidth: { xs: '320px', sm: '384px', md: '448px', lg: '512px', xl: '576px', '2xl': '672px', '3xl': '768px', '6xl': '1152px' },
      fontFamily: {
        sans: ['Poppins', 'Inter', 'ui-sans-serif', 'system-ui', '-apple-system', 'Segoe UI', 'sans-serif'],
        mono: ['"JetBrains Mono"', 'ui-monospace', 'SFMono-Regular', 'Menlo', 'monospace'],
      },
      colors: {
        // Pure neutral grays — zero blue hue. Every "slate" class becomes true dark/gray.
        slate: {
          50:  '#f9f9f9',
          100: '#f2f2f2',
          200: '#e5e5e5',
          300: '#c8c8c8',
          400: '#9a9a9a',
          500: '#6b6b6b',
          600: '#4a4a4a',
          700: '#2e2e2e',
          800: '#1a1a1a',
          900: '#111111',
          950: '#0a0a0a',
        },
        signal: {
          cyan: '#22d3ee',
          teal: '#2dd4bf',
          violet: '#a78bfa',
          indigo: '#818cf8',
          lime:   '#a3e635',
        },
      },
      boxShadow: {
        glow:         '0 0 0 1px rgba(45,212,191,.25), 0 8px 40px -8px rgba(34,211,238,.35)',
        'glow-violet':'0 0 0 1px rgba(167,139,250,.25), 0 8px 40px -8px rgba(139,92,246,.4)',
        card:         '0 1px 0 0 rgba(255,255,255,.04) inset, 0 20px 40px -24px rgba(0,0,0,.7)',
      },
      keyframes: {
        shimmer:      { '0%': { transform: 'translateX(-100%)' }, '100%': { transform: 'translateX(100%)' } },
        'pulse-ring': { '0%': { transform: 'scale(.8)', opacity: '.7' }, '100%': { transform: 'scale(2.4)', opacity: '0' } },
        'spin-slow':  { to: { transform: 'rotate(360deg)' } },
        float:        { '0%,100%': { transform: 'translateY(0)' }, '50%': { transform: 'translateY(-6px)' } },
      },
      animation: {
        'pulse-ring': 'pulse-ring 2s cubic-bezier(.2,.6,.3,1) infinite',
        'spin-slow':  'spin-slow 18s linear infinite',
        float:        'float 6s ease-in-out infinite',
      },
    },
  },
  plugins: [],
}
