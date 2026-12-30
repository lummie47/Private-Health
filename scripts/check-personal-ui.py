"""Prevent retired user-facing labels from returning to either personal APK."""
from pathlib import Path
import re
import sys
import zipfile

REQUIRED = ("Безопасность", "Сверить код", "Отозвать доверие", "Приостановить доступ")
RETIRED = (
    "Диагностика", "Отладка", "Паспорт устройства", "Служба работает",
    "Служба не запущена", "После ответа очередь", "Сейчас очередь пуста",
    "Телефон подтвердил", "Всего принято изменений", "За сеанс подтверждено",
    "Пакет без подтверждения", "Есть пакет без подтверждения", "Фоновые записи",
    "Пульс при выключенном экране", "Получить пакет", "Запросить пакет",
    "Принять сейчас", "Отправить сейчас", "Автоматический приём выключен",
    "Включить автообмен", "Выключить автообмен", "Автообмен · ждём записи",
    "Следующий приём в ", "Очередь пуста", "Автообмен · план на ",
)


def verify(parts):
    missing = set(REQUIRED)
    for data in parts:
        # The Cyrillic labels use the same bytes in DEX MUTF-8 and UTF-8.
        for encoding in ("utf-8", "utf-16le"):
            for label in RETIRED:
                if label.encode(encoding) in data:
                    raise ValueError("Retired label in personal APK: " + label)
            missing = {s for s in missing if s.encode(encoding) not in data}
    if missing:
        raise ValueError("Missing security controls: " + ", ".join(sorted(missing)))


def self_test():
    sample = "|".join(REQUIRED).encode()
    verify([sample])
    for encoding in ("utf-8", "utf-16le"):
        for label in RETIRED:
            try:
                verify([sample, label.encode(encoding)])
            except ValueError:
                continue
            raise AssertionError("Undetected label")
    try:
        verify([b""])
    except ValueError:
        return
    raise AssertionError("Missing controls passed")


if __name__ == "__main__":
    if sys.argv[1:] == ["--self-test"]:
        self_test()
    else:
        path, = sys.argv[1:]
        with zipfile.ZipFile(Path(path)) as apk:
            names = [name for name in apk.namelist() if re.fullmatch(r"classes[0-9]*\.dex", name)]
            if "classes.dex" not in names:
                raise ValueError("Application code missing")
            verify(apk.read(n) for n in ["resources.arsc", *names])
    print("Personal UI checks passed")
