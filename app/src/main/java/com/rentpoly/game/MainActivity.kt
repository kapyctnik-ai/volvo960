package com.rentpoly.game

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.View
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import com.rentpoly.game.databinding.ActivityMainBinding

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        binding.buttonNew.setOnClickListener {
            if (RunActivity.hasSave(this)) {
                AlertDialog.Builder(this)
                    .setTitle("Начать заново?")
                    .setMessage("Текущий забег будет потерян.")
                    .setPositiveButton("Начать") { _, _ -> startRun(false) }
                    .setNegativeButton("Отмена", null)
                    .show()
            } else startRun(false)
        }
        binding.buttonContinue.setOnClickListener { startRun(true) }
        binding.buttonHelp.setOnClickListener { showHelp() }
    }

    private fun startRun(resume: Boolean) {
        startActivity(Intent(this, RunActivity::class.java).putExtra(RunActivity.EXTRA_CONTINUE, resume))
    }

    override fun onResume() {
        super.onResume()
        binding.buttonContinue.visibility = if (RunActivity.hasSave(this)) View.VISIBLE else View.GONE
        val prefs = getSharedPreferences(RunActivity.PREFS, Context.MODE_PRIVATE)
        val bestSeason = prefs.getInt(RunActivity.KEY_BEST_SEASON, 0)
        val bestRent = prefs.getLong(RunActivity.KEY_BEST_RENT, 0)
        binding.textRecord.text = if (bestSeason == 0) "Рекордов пока нет" else "Рекорд: сезон $bestSeason · аренды собрано $bestRent ₽"
    }

    private fun showHelp() {
        AlertDialog.Builder(this).setTitle("Как играть").setMessage(Help.TEXT).setPositiveButton("Понятно", null).show()
    }
}

object Help {
    const val TEXT =
        "Ты один против квоты. Каждый сезон — 6 ходов; за них город должен принести столько аренды, сколько требует сезон. Не собрал — банкрот, забег окончен.\n\n" +
            "Бросай кубик, ходи по кругу. Встал на свободный дом — покупай. Каждый ход в твои дома заезжает по жильцу, и каждый ход все жильцы платят аренду. " +
            "Попал на свой дом — он платит вдвое.\n\n" +
            "После сезона — Рынок: инструменты (постоянные бонусы, 5 слотов), еда (разовые эффекты, 2 слота) и чертежи (улучшают дом: больше жильцов, выше аренда).\n\n" +
            "С третьего сезона случаются катастрофы. Собирай дома одной категории и инструменты, которые их усиливают — так доход растёт в разы. Восемь сезонов — и ты миллиардер."
}
