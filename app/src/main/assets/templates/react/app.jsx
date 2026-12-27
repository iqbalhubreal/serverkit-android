// Edit this file and save: the page reloads by itself.
const { useState } = React;

function App() {
  const [items, setItems] = useState(['Try editing app.jsx']);
  const [text, setText] = useState('');

  function add(event) {
    event.preventDefault();
    if (!text.trim()) return;
    setItems([...items, text.trim()]);
    setText('');
  }

  return (
    <>
      <h1>React {React.version}</h1>
      <form className="row" onSubmit={add}>
        <input value={text} onChange={e => setText(e.target.value)} placeholder="New item" />
        <button>Add</button>
      </form>
      <ul>
        {items.map((item, i) => <li key={i}>{item}</li>)}
      </ul>
    </>
  );
}

ReactDOM.createRoot(document.getElementById('root')).render(<App />);
