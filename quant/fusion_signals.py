"""Closed-bar features and purged rolling Qlib forecasts for the BTC experiment."""
import numpy as np
import pandas as pd
import vectorbt as vbt
from qlib.contrib.model.linear import LinearModel
from qlib.data.dataset import DatasetH
from qlib.data.dataset.handler import DataHandlerLP
from sklearn.linear_model import LogisticRegression

from candidate_baseline import BASE_COST_BPS, STEP, SYMBOL, WARM_RESERVE, WINDOW, time_string
from fusion_plan import ATR_MULTIPLE, HORIZON

ROUND_TRIP = 2 * BASE_COST_BPS / 10_000


def features(rows):
    frame = pd.DataFrame([row[:6] for row in rows], columns=['start', 'open', 'high', 'low', 'close', 'volume'])
    frame = frame.astype(float)
    frame.index = pd.to_datetime(frame.start.astype('int64') + STEP, unit='ms')
    close = frame.close
    fast = vbt.MA.run(close, window=20).ma
    slow = vbt.MA.run(close, window=99).ma
    spread = fast - slow
    # Match vn.py's strict inequalities, including the behaviour on ties.
    frame['cross'] = np.select([(spread > 0) & (spread.shift() < 0),
                                (spread < 0) & (spread.shift() > 0)], [1, -1], default=0)
    previous = close.shift()
    true_range = pd.concat([frame.high - frame.low, (frame.high - previous).abs(),
                            (frame.low - previous).abs()], axis=1).max(axis=1)
    frame['atr'] = true_range.rolling(14).mean() / close
    frame['momentum'] = close.pct_change(6)
    frame['trend'] = spread / close
    frame['volatility'] = close.pct_change().rolling(20).std()
    frame['relativeVolume'] = frame.volume / frame.volume.rolling(20).mean().replace(0, np.nan)
    # Close of t is known at decision time. Enter no earlier than open of t+1.
    frame['label'] = close.shift(-HORIZON) / frame.open.shift(-1) - 1
    return frame


def forecast(frame, first, last):
    columns = ['atr', 'momentum', 'trend', 'volatility', 'relativeVolume']
    # Exclude training labels touching the first evaluation bar.
    if first <= HORIZON or first >= len(frame) or last <= first:
        raise ValueError('Insufficient continuous history for training')
    train = frame.iloc[:first-HORIZON].dropna(subset=columns + ['label'])
    test = frame.iloc[first:last]
    if len(train) < 100 or test[columns].isna().any().any():
        raise ValueError('Insufficient continuous history for training')
    x = pd.concat([train[columns], test[columns]])
    x = (x - train[columns].mean()) / train[columns].std().replace(0, 1)
    table = pd.concat({'feature': x, 'label': train[['label']].reindex(x.index)}, axis=1)
    table.index = pd.MultiIndex.from_product([x.index, [SYMBOL]], names=['datetime', 'instrument'])
    dataset = DatasetH(handler=DataHandlerLP.from_df(table),
                       segments={'train': (train.index[0], train.index[-1]), 'test': (test.index[0], test.index[-1])})
    model = LinearModel(estimator='ridge', alpha=10, fit_intercept=True)
    model.fit(dataset)
    predictions = model.predict(dataset).to_numpy()
    classes = (train.label > 0).astype(int)
    if classes.nunique() == 2:
        classifier = LogisticRegression(max_iter=300).fit(x.iloc[:len(train)], classes)
        probabilities = classifier.predict_proba(x.iloc[len(train):])[:, 1]
    else:
        probabilities = np.full(len(test), classes.iloc[0])
    label_span = pd.Timedelta(milliseconds=HORIZON * STEP)
    return predictions, probabilities, {'trainRows': len(train), 'trainLabelEnd': str(train.index[-1] + label_span),
                                        'testStart': str(test.index[0])}


def signals(rows):
    frame = features(rows)
    events, folds = [], []
    for first in range(WARM_RESERVE, len(rows), WINDOW):
        predictions, probabilities, fold = forecast(frame, first, first + WINDOW)
        folds.append(fold)
        for offset, row in enumerate(frame.iloc[first:first+WINDOW].itertuples()):
            if not row.cross:
                continue
            direction = int(row.cross)
            expected = float(predictions[offset])
            up = float(probabilities[offset])
            atr = row.atr >= ATR_MULTIPLE * ROUND_TRIP
            start = int(row.start)
            events.append({'barOpen': start, 'signalAt': time_string(start + STEP), 'direction': direction,
                           'atrFraction': row.atr, 'forecast': expected, 'probabilityUp': up,
                           'allow': {'baseline': True, 'atr': atr,
                                     'logistic': atr and direction * (up - 0.5) > 0,
                                     'qlib': atr and direction * expected > ROUND_TRIP}})
    return events, folds
