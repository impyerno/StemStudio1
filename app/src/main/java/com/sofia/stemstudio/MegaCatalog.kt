package com.sofia.stemstudio

/** All 53 heads are available; automatic labels are only proposals, not ground truth. */
internal object MegaCatalog {
    val titles=linkedMapOf(
        "accordion" to "Акордеон", "acoustic-guitar" to "Акустична китара", "back-vocal" to "Беквокал",
        "banjo" to "Банджо", "bass" to "Бас", "bassoon" to "Фагот", "bells" to "Камбани", "bowed_strings" to "Лъкови струнни",
        "brass" to "Медни духови", "cello" to "Виолончело", "clarinet" to "Кларинет", "congas" to "Конги", "digital-piano" to "Електрическо пиано",
        "dobro" to "Добро", "double-bass" to "Контрабас", "drums" to "Барабани", "electric-guitar" to "Електрическа китара",
        "flute" to "Флейта", "french-horn" to "Валдхорна", "glockenspiel" to "Глокеншпил", "guitar" to "Китара",
        "harmonica" to "Хармоника", "harp" to "Арфа", "harpsichord" to "Клавесин", "hh" to "Хай-хет", "keys" to "Клавишни",
        "kick" to "Каса", "lead-vocal" to "Водещ вокал", "mandolin" to "Мандолина", "marimba" to "Маримба", "oboe" to "Обой",
        "organ" to "Орган", "percussion" to "Перкусии", "piano" to "Пиано", "saxophone" to "Саксофон", "sitar" to "Ситар",
        "snare" to "Малък барабан", "strings" to "Струнни", "synth" to "Синтезатор", "tambourine" to "Тамбурин", "timpani" to "Тимпани",
        "toms" to "Томове", "triangle" to "Триангел", "trombone" to "Тромбон", "trumpet" to "Тромпет", "tuba" to "Туба",
        "ukulele" to "Укулеле", "viola" to "Виола", "violin" to "Цигулка", "vocal" to "Вокал", "wind" to "Духови",
        "wind-chimes" to "Вятърни звънци", "woodwind" to "Дървени духови")
    val aliases=mapOf(
        "accordion" to listOf("Accordion"),"acoustic-guitar" to listOf("Acoustic guitar"),"banjo" to listOf("Banjo"),"bass" to listOf("Bass guitar"),
        "bells" to listOf("Bell","Tubular bells","Jingle bell"),"bowed_strings" to listOf("Bowed string instrument"),"brass" to listOf("Brass instrument"),
        "cello" to listOf("Cello"),"clarinet" to listOf("Clarinet"),"digital-piano" to listOf("Electric piano"),"dobro" to listOf("Steel guitar, slide guitar"),
        "double-bass" to listOf("Double bass"),"drums" to listOf("Drum kit","Drum machine","Drum","Cymbal"),"electric-guitar" to listOf("Electric guitar"),
        "flute" to listOf("Flute"),"french-horn" to listOf("French horn"),"glockenspiel" to listOf("Glockenspiel"),"guitar" to listOf("Guitar"),
        "harmonica" to listOf("Harmonica"),"harp" to listOf("Harp"),"harpsichord" to listOf("Harpsichord"),"hh" to listOf("Hi-hat"),"keys" to listOf("Keyboard (musical)"),
        "kick" to listOf("Bass drum"),"mandolin" to listOf("Mandolin"),"marimba" to listOf("Marimba, xylophone"),"organ" to listOf("Organ","Electronic organ","Hammond organ"),
        "percussion" to listOf("Percussion","Tabla","Maraca","Gong","Wood block"),"piano" to listOf("Piano"),"saxophone" to listOf("Saxophone"),"sitar" to listOf("Sitar"),
        "snare" to listOf("Snare drum"),"strings" to listOf("String section"),"synth" to listOf("Synthesizer"),"tambourine" to listOf("Tambourine"),"timpani" to listOf("Timpani"),
        "trombone" to listOf("Trombone"),"trumpet" to listOf("Trumpet"),"ukulele" to listOf("Ukulele"),"violin" to listOf("Violin, fiddle"),
        "vocal" to listOf("Singing","Vocal music","Choir","Rapping","Chant"),"wind" to listOf("Wind instrument, woodwind instrument","Bagpipes","Didgeridoo","Shofar"),
        "wind-chimes" to listOf("Wind chime"))
    // Parent outputs and child outputs overlap; use a broad stem only if no specific member is selected.
    val children=mapOf("guitar" to setOf("acoustic-guitar","electric-guitar","dobro"),"keys" to setOf("piano","digital-piano","organ","harpsichord","synth"),
        "bowed_strings" to setOf("cello","violin","viola","double-bass"),"strings" to setOf("bowed_strings","cello","violin","viola","double-bass"),
        "brass" to setOf("trumpet","trombone","tuba","french-horn"),"woodwind" to setOf("clarinet","flute","oboe","bassoon","saxophone"),
        "wind" to setOf("woodwind","brass","clarinet","flute","oboe","bassoon","saxophone","trumpet","trombone","tuba","french-horn"),
        "vocal" to setOf("lead-vocal","back-vocal"),"drums" to setOf("snare","kick","hh","toms"),"percussion" to setOf("congas","tambourine","timpani","triangle","marimba","glockenspiel"))
    fun choose(scores:Map<String,Float>,manual:Set<String>):List<String> {
        val selected=aliases.filter { (_,labels)-> labels.any{(scores[it]?:0f)>=0.12f} }.keys.toMutableSet()
        selected.addAll(manual.filter { titles.containsKey(it) })
        // Drum kit should remain complete when auto-selected; finer manual selection is explicit.
        if("drums" in selected && manual.none{it in children.getValue("drums")}) selected.removeAll(children.getValue("drums"))
        for((parent,sub) in children) if(parent !in manual && sub.any{it in selected}) selected.remove(parent)
        // Explicit child override prevents duplication of a selected broad output.
        for((parent,sub) in children) if(parent in manual) selected.removeAll(sub.filter{it !in manual}.toSet())
        return titles.keys.filter { it in selected }
    }
}
