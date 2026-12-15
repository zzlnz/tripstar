import type { Config } from 'tailwindcss'

export default {
  content: ['./index.html', './src/**/*.{ts,tsx}'],
  theme: {
    extend: {
      colors: {
        primary: {
          DEFAULT: 'rgb(var(--apple-primary-rgb) / <alpha-value>)',
          hover: 'rgb(var(--apple-primary-hover-rgb) / <alpha-value>)',
          soft: 'var(--apple-primary-soft)',
        },
        accent: {
          DEFAULT: 'rgb(var(--apple-orange-rgb) / <alpha-value>)',
          soft: 'var(--apple-orange-soft)',
        },
        apple: {
          blue: 'rgb(var(--apple-primary-rgb) / <alpha-value>)',
          green: 'rgb(var(--apple-green-rgb) / <alpha-value>)',
          orange: 'rgb(var(--apple-orange-rgb) / <alpha-value>)',
          red: 'rgb(var(--apple-red-rgb) / <alpha-value>)',
          indigo: 'rgb(var(--apple-indigo-rgb) / <alpha-value>)',
          pink: 'rgb(var(--apple-pink-rgb) / <alpha-value>)',
          purple: 'rgb(var(--apple-purple-rgb) / <alpha-value>)',
          teal: 'rgb(var(--apple-teal-rgb) / <alpha-value>)',
        },
        bg: 'rgb(var(--apple-bg-rgb) / <alpha-value>)',
        surface: {
          DEFAULT: 'rgb(var(--apple-surface-rgb) / <alpha-value>)',
          soft: 'rgb(var(--apple-surface-soft-rgb) / <alpha-value>)',
          elevated: 'rgb(var(--apple-surface-elevated-rgb) / <alpha-value>)',
        },
        line: {
          DEFAULT: 'var(--apple-separator)',
          strong: 'var(--apple-separator-strong)',
        },
        ink: {
          DEFAULT: 'rgb(var(--apple-label-rgb) / <alpha-value>)',
          secondary: 'var(--apple-label-secondary)',
          muted: 'var(--apple-label-tertiary)',
        },
      },
      borderRadius: {
        sm: '10px',
        md: '12px',
        lg: '16px',
        xl: '20px',
        '2xl': '24px',
        pill: '9999px',
      },
      boxShadow: {
        sm: 'var(--apple-shadow-sm)',
        md: 'var(--apple-shadow-md)',
        lg: 'var(--apple-shadow-lg)',
        xl: 'var(--apple-shadow-xl)',
      },
      fontFamily: {
        sans: [
          '-apple-system',
          'BlinkMacSystemFont',
          'SF Pro Display',
          'SF Pro Text',
          'PingFang SC',
          'Helvetica Neue',
          'Arial',
          'sans-serif',
        ],
        mono: ['SF Mono', 'Menlo', 'Monaco', 'Courier New', 'monospace'],
      },
      fontSize: {
        xs: ['11px', '1.45'],
        sm: ['12px', '1.45'],
        base: ['13px', '1.5'],
        md: ['14px', '1.55'],
        lg: ['15px', '1.45'],
        xl: ['17px', '1.35'],
        '2xl': ['20px', '1.3'],
        '3xl': ['28px', '1.22'],
        '4xl': ['34px', '1.18'],
      },
      transitionTimingFunction: {
        spring: 'cubic-bezier(0.34, 1.56, 0.64, 1)',
        apple: 'cubic-bezier(0.25, 0.1, 0.25, 1)',
      },
      keyframes: {
        'fade-up': {
          from: { opacity: '0', transform: 'translateY(8px) scale(0.99)' },
          to: { opacity: '1', transform: 'translateY(0) scale(1)' },
        },
        'scale-in': {
          from: { opacity: '0', transform: 'translate(-50%, -48%) scale(0.96)' },
          to: { opacity: '1', transform: 'translate(-50%, -50%) scale(1)' },
        },
        pulseSoft: {
          '0%, 100%': { opacity: '1' },
          '50%': { opacity: '0.42' },
        },
      },
      animation: {
        'fade-up': 'fade-up 260ms cubic-bezier(0.25, 0.1, 0.25, 1)',
        'scale-in': 'scale-in 240ms cubic-bezier(0.34, 1.56, 0.64, 1)',
        'pulse-soft': 'pulseSoft 1.5s ease-in-out infinite',
      },
    },
  },
  plugins: [],
} satisfies Config
