"""Fixed parameters shared by the 4H scheduler, simulation and research engines."""

PLAN = 'btc-4h-sma20-99-atr4-ridge-v1'
CASES = ('baseline', 'atr', 'logistic', 'qlib')
HORIZON = 6
ATR_MULTIPLE = 4
REVIEW_DAYS = 90
REVIEW_TRADES = 20
MAX_DECISION_DELAY_MS = 5 * 60 * 1000
