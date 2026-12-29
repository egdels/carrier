// The letter at the top: its link asks before it opens, as in the app. Here it leads nowhere.
{
  const ask = document.querySelector('.ask'), link = document.querySelector('.bad'), say = document.querySelector('.say');
  link.addEventListener('click', () => { ask.show(); say.textContent = say.dataset.seen; });
  for (const button of ask.querySelectorAll('button')) {
    button.addEventListener('click', () => { ask.close(); say.textContent = say.dataset[button.className]; link.focus(); });
  }
  ask.addEventListener('keydown', e => { if (e.key === 'Escape') ask.querySelector('.stay').click(); });
}
