package ru.liftzip.mail

enum class MailLayout(val key: String, val title: String, val detail: String) {
    BY_DATE("by-date", "У даты", "Аватарки и цветные стрелки рядом с датой"),
    LABELS("labels", "С подписями", "Без аватарок. Под текстом — ящик и отметки «Вы ответили» или «Вы переслали»");

    companion object {
        fun fromKey(key: String?) = entries.firstOrNull { it.key == key } ?: BY_DATE
    }
}

enum class MailStyle(val key: String,val title: String,val detail: String) {
    STANDARD("standard","Стандартный","Привычный вид приложения"),
    COZY("cozy","Уютный","Тёплый фон и кот на ветке"),
    BUSINESS("business","Деловой","Голубой рабочий стол и синие акценты"),
    FOREST("forest","Forest · Лес","Солнечный хвойный лес и мягкий зелёный фон"),
    FROST("frost","Frost · Горы","Снежные вершины и светло-голубые акценты"),
    EMERALD("emerald","Emerald · Листья","Свежие листья с каплями и зелёные акценты"),
    MEADOW("meadow","Meadow · Луг","Ромашка, божья коровка и светлый луг");
    val lightNature: Boolean get()=when(this){FOREST,FROST,EMERALD,MEADOW->true;else->false}
    companion object {fun fromKey(key: String?)=entries.firstOrNull{it.key==key}?:STANDARD}
}
