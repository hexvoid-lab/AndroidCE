#pragma once
#include <string>

// Текстовый протокол root-демона. Одна команда = одна строка, ответ начинается
// с "OK" или "ERR". Подробности - в README.
std::string Dispatch(const std::string& line);
